package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CameraCaptureSession;
import com.github.auties00.smalt.capture.CameraControls;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.CaptureMode;
import com.github.auties00.smalt.capture.CompressedCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;
import com.github.auties00.smalt.capture.internal.NativeCameraControls;
import com.github.auties00.smalt.capture.internal.PacketQueue;
import com.github.auties00.smalt.capture.internal.convert.ConversionKernel;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.track.Packet;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Captures a PipeWire camera ({@link PipeWireCameras}), a {@code libcamera} camera or a camera reached
 * through the camera portal.
 *
 * <p>Opening connects ({@link PipeWireGraph}), finds the camera's node by its name, lists its offers and
 * chooses the one of the mode ({@link PipeWireCameraFormats#select}), then connects a consumer stream to
 * the node offering exactly that format, size and rate, and waits until the node agrees. The buffers are
 * mapped by PipeWire, whatever memory the node shares (plain, {@code memfd} or DMA-BUF), and read on the
 * loop's thread: the planes of a raw frame are assembled ({@link V4l2FrameLayout}) into a
 * {@link RawFrameExchange}, from which {@link #read()} converts the newest frame to 4:2:0
 * ({@link FrameConverter}); the frames of a session opened {@linkplain #openCompressed compressed} are
 * queued undecoded in a {@link PacketQueue}. The layout of a raw frame follows the strides of the first
 * buffer; a node that later changes them ends the session with a failure. The session manager must link the
 * stream to that node and no other ({@link #STREAM_PROPERTIES}). The stream ends when the node
 * goes away (the camera was unplugged, or the user revoked the portal's permission): {@link #read()}
 * then returns {@code null}.
 *
 * <p>PipeWire describes no camera control the way Video4Linux2 does, so the session's controls offer
 * none.
 */
final class PipeWireCameraSession implements CameraCaptureSession {
    /**
     * How long the format negotiation may take.
     */
    private static final int FORMAT_TIMEOUT_SECONDS = 15;

    /**
     * The properties of the stream. The session manager links a stream to its target, but one that finds the
     * target missing or unusable may take the default camera instead, at once or when the target goes away;
     * WirePlumber 0.4 does not with {@code node.dont-reconnect}, and WirePlumber 0.5 with
     * {@code node.dont-fallback}. {@code node.dont-move} keeps a stored choice from overriding the target.
     */
    private static final String STREAM_PROPERTIES = "media.type=Video media.category=Capture media.role=Camera"
            + " node.dont-reconnect=true node.dont-fallback=true node.dont-move=true";

    /**
     * What the error of a stream says whose target is missing: on a stream that has run, that its camera went away.
     */
    private static final String TARGET_GONE = "target not found";

    /**
     * The memory types accepted: plain memory, {@code memfd} and DMA-BUF, all mapped by the stream.
     */
    private static final int MEMORY_TYPES = 1 << PipeWire.DATA_MEM_PTR | 1 << PipeWire.DATA_MEM_FD | 1 << PipeWire.DATA_DMA_BUF;

    /**
     * The most planes a buffer has.
     */
    private static final int MAX_PLANES = 4;

    /**
     * The offsets of {@code spa_chunk.offset}, {@code size}, {@code stride} and {@code flags}.
     */
    private static final long CHUNK_OFFSET = 0, CHUNK_SIZE = 4, CHUNK_STRIDE = 8, CHUNK_FLAGS = 12;

    /**
     * The consecutive frames that cannot be converted before {@link #read()} fails.
     */
    private static final int MAX_UNUSABLE_FRAMES = 30;

    /**
     * The camera.
     */
    private final CaptureDevice.Camera camera;

    /**
     * The chosen offer.
     */
    private final PipeWireCameraFormats.Offer offer;

    /**
     * The connection, closed after the stream.
     */
    private final PipeWireGraph graph;

    /**
     * The queue of a compressed session, or {@code null} for a picture session.
     */
    private final PacketQueue packets;

    /**
     * The arena of the stream's callbacks, hook and parameters.
     */
    private final Arena arena = Arena.ofShared();

    /**
     * The consumer stream.
     */
    private MemorySegment stream = MemorySegment.NULL;

    /**
     * The negotiated format's color; written by the loop's thread.
     */
    private volatile ColorInfo color;

    /**
     * The stream's last state; written by the loop's thread.
     */
    private volatile int state = PipeWire.STATE_UNCONNECTED;

    /**
     * Whether the stream reached the streaming state.
     */
    private volatile boolean streamed;

    /**
     * The error of a failed stream, or {@code null}; written by the loop's thread.
     */
    private volatile String error;

    /**
     * The frames, once the first raw buffer fixed their layout; {@code null} before.
     */
    private volatile Frames frames;

    /**
     * Guards {@link #frames}, {@link #ended}, {@link #endFailure} and {@link #closed}.
     */
    private final ReentrantLock framesLock = new ReentrantLock();

    /**
     * Signaled with {@link #framesLock} when {@link #frames} is set or the stream ends.
     */
    private final Condition framesReady = framesLock.newCondition();

    /**
     * Whether the stream ended before the first raw buffer; guarded by {@link #framesLock}.
     */
    private boolean ended;

    /**
     * The failure that ended the stream before the first raw buffer, or {@code null}.
     */
    private Throwable endFailure;

    /**
     * The scratch copy of a compressed frame; used by the loop's thread.
     */
    private byte[] packet = new byte[0];

    /**
     * The origin of the timestamps.
     */
    private final long origin = System.nanoTime();

    /**
     * Serializes the readers.
     */
    private final ReentrantLock readLock = new ReentrantLock();

    /**
     * The consecutive frames that could not be converted; guarded by {@link #readLock}.
     */
    private int unusable;

    /**
     * Whether the session is closed; guarded by {@link #framesLock}.
     */
    private boolean closed;

    /**
     * The layout, converter and exchange of the raw frames, fixed by the first buffer.
     *
     * @param layout where the planes lie in a buffer and in the assembled frame
     * @param strides the strides of the buffer the layout was made for
     * @param converter the converter of the assembled frames
     * @param exchange the exchange of the assembled frames
     */
    private record Frames(V4l2FrameLayout layout, int[] strides, FrameConverter converter, RawFrameExchange exchange) {
    }

    /**
     * Creates a session of a chosen offer.
     */
    private PipeWireCameraSession(CaptureDevice.Camera camera, PipeWireCameraFormats.Offer offer, PipeWireGraph graph,
                                  boolean compressed) {
        this.camera = camera;
        this.offer = offer;
        this.graph = graph;
        this.packets = compressed ? new PacketQueue(offer.offer().format().family()) : null;
    }

    /**
     * Opens a picture session of a camera.
     *
     * @param camera a camera {@link PipeWireCameras} listed
     * @param mode the mode, or {@code null} for the default
     * @return the session
     * @throws CaptureException.Unsupported if the camera cannot capture {@code mode}
     * @throws CaptureException if the camera is gone or the stream fails
     * @throws InterruptedException if the thread is interrupted while it waits for the camera
     */
    static PipeWireCameraSession open(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException, InterruptedException {
        return open(camera, mode, false);
    }

    /**
     * Opens a session of a camera that passes its compressed frames on undecoded.
     *
     * @param camera a camera {@link PipeWireCameras} listed
     * @param mode a mode of a compressed family
     * @return the session
     * @throws CaptureException.Unsupported if the camera cannot capture {@code mode}
     * @throws CaptureException if the camera is gone or the stream fails
     * @throws InterruptedException if the thread is interrupted while it waits for the camera
     */
    static CompressedCaptureSession openCompressed(CaptureDevice.Camera camera, CaptureMode mode)
            throws CaptureException, InterruptedException {
        var session = open(camera, mode, true);
        return new CompressedCaptureSession() {
            @Override
            public CaptureDevice.Camera device() {
                return session.device();
            }

            @Override
            public CaptureMode mode() {
                return session.mode();
            }

            @Override
            public CameraControls controls() {
                return session.controls();
            }

            @Override
            public Packet read() throws CaptureException, InterruptedException {
                return session.packets.take();
            }

            @Override
            public long dropped() {
                return session.packets.dropped();
            }

            @Override
            public void close() {
                session.close();
            }
        };
    }

    /**
     * Connects, chooses the offer and opens the stream.
     */
    private static PipeWireCameraSession open(CaptureDevice.Camera camera, CaptureMode mode, boolean compressed)
            throws CaptureException, InterruptedException {
        var graph = PipeWireCameras.connect();
        if (graph == null) {
            throw new CaptureException.DeviceUnavailable("the camera " + camera.name() + " is not connected");
        }
        PipeWireCameraSession session = null;
        try {
            var node = PipeWireCameras.node(graph, camera.id());
            if (node == null) {
                throw new CaptureException.DeviceUnavailable("the camera " + camera.name() + " is not connected");
            }
            var offer = PipeWireCameraFormats.select(PipeWireCameraFormats.offers(graph.enumFormats(node.id())), mode, compressed);
            if (compressed != offer.offer().format().compressed()) {
                throw new CaptureException.Unsupported("pipewire camera mode", "the camera sends " + offer.offer().format()
                        + (compressed ? ", which is not compressed" : ", which a picture session does not decode"));
            }
            session = new PipeWireCameraSession(camera, offer, graph, compressed);
            session.connect(node.id());
            return session;
        } catch (Throwable failure) {
            if (session != null) {
                session.close();
            } else {
                graph.close();
            }
            throw failure;
        }
    }

    /**
     * Connects the stream to the node and waits for the format.
     */
    private void connect(int node) throws CaptureException.DeviceFailure, InterruptedException {
        var lookup = MethodHandles.lookup();
        MemorySegment events;
        try {
            var linker = Native.LINKER;
            events = arena.allocate(PipeWire.STREAM_EVENTS);
            events.set(JAVA_INT, 0, PipeWire.VERSION_STREAM_EVENTS);
            events.set(ADDRESS, PipeWire.EVENTS_STATE_CHANGED, linker.upcallStub(lookup.findVirtual(PipeWireCameraSession.class,
                    "onState", MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, MemorySegment.class))
                    .bindTo(this), PipeWire.STATE_CHANGED, arena));
            events.set(ADDRESS, PipeWire.EVENTS_PARAM_CHANGED, linker.upcallStub(lookup.findVirtual(PipeWireCameraSession.class,
                    "onParam", MethodType.methodType(void.class, MemorySegment.class, int.class, MemorySegment.class))
                    .bindTo(this), PipeWire.PARAM_CHANGED, arena));
            events.set(ADDRESS, PipeWire.EVENTS_PROCESS, linker.upcallStub(lookup.findVirtual(PipeWireCameraSession.class,
                    "onProcess", MethodType.methodType(void.class, MemorySegment.class)).bindTo(this), PipeWire.PROCESS, arena));
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
        var pod = offer.enumFormat();
        var params = arena.allocate(ADDRESS);
        var copy = arena.allocate(pod.length, 8);
        MemorySegment.copy(pod, 0, copy, JAVA_BYTE, 0, pod.length);
        params.set(ADDRESS, 0, copy);
        var loop = graph.loop();
        PipeWire.lock(loop);
        try {
            stream = PipeWire.streamNew(graph.core(), "smalt-camera", STREAM_PROPERTIES);
            if (stream.equals(MemorySegment.NULL)) {
                throw new CaptureException.DeviceFailure("pw_stream_new", "cannot create a PipeWire stream");
            }
            PipeWire.addListener(stream, arena.allocate(PipeWire.HOOK), events);
            var connected = PipeWire.connectStream(stream, node, params, 1);
            if (connected < 0) {
                throw new CaptureException.DeviceFailure("pw_stream_connect", connected,
                        "cannot connect to the camera " + camera.name() + " (" + connected + ")");
            }
            var deadline = System.nanoTime() + FORMAT_TIMEOUT_SECONDS * 1_000_000_000L;
            while (color == null && state != PipeWire.STATE_ERROR) {
                var left = (deadline - System.nanoTime()) / 1_000_000_000L;
                if (left <= 0) {
                    break;
                }
                PipeWire.timedWait(loop, 1);
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
            }
            if (color == null) {
                throw new CaptureException.DeviceFailure("pw_stream_connect", "the camera " + camera.name() + " did not negotiate a format: "
                        + (state == PipeWire.STATE_ERROR ? "the stream failed: " + error
                        : "no format within " + FORMAT_TIMEOUT_SECONDS + " seconds"));
            }
        } finally {
            PipeWire.unlock(loop);
        }
    }

    /**
     * Receives a stream state change on the loop's thread.
     */
    private void onState(MemorySegment data, int old, int current, MemorySegment message) {
        try {
            state = current;
            if (current == PipeWire.STATE_ERROR) {
                error = message.equals(MemorySegment.NULL) ? "unknown error" : message.reinterpret(4096).getString(0);
                end(streamed && error.contains(TARGET_GONE) ? null
                        : new CaptureException.DeviceFailure("pw_stream", "the camera " + camera.name() + " failed: " + error));
            } else if (current == PipeWire.STATE_STREAMING) {
                streamed = true;
            } else if (current == PipeWire.STATE_UNCONNECTED && streamed) {
                end(null);
            }
            PipeWire.signal(graph.loop());
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives the negotiated format on the loop's thread and answers it with the memory types read.
     */
    private void onParam(MemorySegment data, int id, MemorySegment param) {
        try {
            if (id == SpaPod.PARAM_FORMAT && !param.equals(MemorySegment.NULL)) {
                var size = Integer.toUnsignedLong(param.reinterpret(8).get(JAVA_INT, 0));
                if (size <= 64 * 1024) {
                    var properties = SpaPod.readObject(param.reinterpret(8 + size).toArray(JAVA_BYTE));
                    if (properties != null && accepts(properties)) {
                        try (var scope = Arena.ofConfined()) {
                            var buffers = SpaPod.buffers(MEMORY_TYPES);
                            var pointers = scope.allocate(ADDRESS);
                            var pod = scope.allocate(buffers.length, 8);
                            MemorySegment.copy(buffers, 0, pod, JAVA_BYTE, 0, buffers.length);
                            pointers.set(ADDRESS, 0, pod);
                            PipeWire.updateParams(stream, pointers, 1);
                        }
                        color = PipeWireCameraFormats.color(properties, offer.offer().format());
                    }
                }
            }
            PipeWire.signal(graph.loop());
        } catch (Throwable ignored) {
            // a malformed format leaves the color unknown; the open times out
        }
    }

    /**
     * Returns whether a negotiated format is the offer's.
     */
    private boolean accepts(Map<Integer, SpaPod.Values> properties) {
        var size = properties.get(SpaPod.KEY_VIDEO_SIZE) == null ? null : properties.get(SpaPod.KEY_VIDEO_SIZE).fixed();
        return PipeWireCameraFormats.single(properties.get(SpaPod.KEY_MEDIA_SUBTYPE)) == offer.subtype()
                && (offer.subtype() != SpaPod.SUBTYPE_RAW || PipeWireCameraFormats.single(properties.get(SpaPod.KEY_VIDEO_FORMAT)) == offer.format())
                && size != null && size[0] == offer.offer().width() && size[1] == offer.offer().height();
    }

    /**
     * Reads the newest filled buffer on the loop's thread and returns every buffer.
     */
    private void onProcess(MemorySegment data) {
        try {
            var newest = MemorySegment.NULL;
            while (true) {
                var buffer = PipeWire.dequeue(stream);
                if (buffer.equals(MemorySegment.NULL)) {
                    break;
                }
                if (!newest.equals(MemorySegment.NULL)) {
                    PipeWire.queue(stream, newest);
                }
                newest = buffer;
            }
            if (newest.equals(MemorySegment.NULL)) {
                return;
            }
            try {
                take(newest);
            } finally {
                PipeWire.queue(stream, newest);
            }
        } catch (Throwable failure) {
            end(failure);
        }
    }

    /**
     * Copies a buffer into the exchange or the packet queue.
     *
     * @throws CaptureException.DeviceFailure if a call to the device fails
     * @throws CaptureException.Unsupported if the buffer's layout changed since the first buffer
     */
    private void take(MemorySegment buffer) throws CaptureException.DeviceFailure, CaptureException.Unsupported {
        var spa = buffer.reinterpret(8).get(ADDRESS, 0).reinterpret(PipeWire.SPA_BUFFER.byteSize());
        var count = spa.get(JAVA_INT, PipeWire.BUFFER_N_DATAS);
        if (count < 1 || count > MAX_PLANES) {
            return;
        }
        var datas = spa.get(ADDRESS, PipeWire.BUFFER_DATAS).reinterpret(count * PipeWire.SPA_DATA.byteSize());
        var memory = new MemorySegment[count];
        var offsets = new long[count];
        var used = new long[count];
        var strides = new int[count];
        for (var plane = 0; plane < count; plane++) {
            var datum = datas.asSlice(plane * PipeWire.SPA_DATA.byteSize(), PipeWire.SPA_DATA.byteSize());
            var pointer = datum.get(ADDRESS, PipeWire.DATA_DATA);
            var chunk = datum.get(ADDRESS, PipeWire.DATA_CHUNK);
            if (pointer.equals(MemorySegment.NULL) || chunk.equals(MemorySegment.NULL)) {
                return;
            }
            chunk = chunk.reinterpret(PipeWire.SPA_CHUNK.byteSize());
            if ((chunk.get(JAVA_INT, CHUNK_FLAGS) & (PipeWire.CHUNK_CORRUPTED | PipeWire.CHUNK_EMPTY)) != 0) {
                return;
            }
            memory[plane] = pointer.reinterpret(Integer.toUnsignedLong(datum.get(JAVA_INT, PipeWire.DATA_MAXSIZE)));
            offsets[plane] = Integer.toUnsignedLong(chunk.get(JAVA_INT, CHUNK_OFFSET));
            used[plane] = offsets[plane] + Integer.toUnsignedLong(chunk.get(JAVA_INT, CHUNK_SIZE));
            strides[plane] = Math.max(0, chunk.get(JAVA_INT, CHUNK_STRIDE));
        }
        var timestamp = (System.nanoTime() - origin) / 1_000;
        if (packets != null) {
            var length = (int) Math.min(Integer.MAX_VALUE, Math.min(used[0], memory[0].byteSize()) - offsets[0]);
            if (length <= 0) {
                return;
            }
            if (packet.length < length) {
                packet = new byte[length];
            }
            MemorySegment.copy(memory[0], JAVA_BYTE, offsets[0], packet, 0, length);
            packets.offer(packet, length, timestamp);
            return;
        }
        var current = frames;
        if (current == null) {
            current = frames(count, strides, memory[0].byteSize());
        } else if (!Arrays.equals(current.strides(), strides) && !offer.offer().format().compressed()) {
            throw new CaptureException.DeviceFailure("pw_stream_dequeue_buffer", "the camera changed the layout of its buffers");
        }
        var frame = current.exchange().producerFrame();
        var length = current.layout().copy(memory, offsets, used, false, frame.data());
        if (length > 0) {
            frame.set(length, timestamp);
            current.exchange().publish();
        }
    }

    /**
     * Fixes the layout of the raw frames from the first buffer and wakes the readers.
     *
     * @param planes the data blocks of the buffer
     * @param strides their strides
     * @param maxSize the size of the first block, the capacity of a compressed frame
     * @return the frames
     * @throws CaptureException.Unsupported if the buffer's planes do not match the format
     */
    private Frames frames(int planes, int[] strides, long maxSize) throws CaptureException.Unsupported {
        var format = PipeWireCameraFormats.pixelFormat(offer.subtype(), offer.format(), planes);
        if (format == null || format.memoryPlanes() != planes) {
            throw new CaptureException.Unsupported("pipewire camera format", "the camera sends " + offer.offer().format() + " in "
                    + planes + " planes");
        }
        var layout = new V4l2FrameLayout(format, offer.offer().width(), offer.offer().height(), V4l2.FIELD_NONE,
                format.compressed() ? new int[]{0} : strides);
        var capacity = format.compressed() ? (int) Math.min(Integer.MAX_VALUE - 8, maxSize) : layout.frameBytes();
        var created = new Frames(layout, strides.clone(), new FrameConverter(layout, color, ConversionKernel.INSTANCE),
                new RawFrameExchange(capacity));
        framesLock.lock();
        try {
            frames = created;
            if (closed) {
                created.exchange().close();
            }
            framesReady.signalAll();
        } finally {
            framesLock.unlock();
        }
        return created;
    }

    /**
     * Ends the stream: the readers receive the frames already taken, then {@code null} or the failure.
     *
     * @param failure the cause, or {@code null} when the camera simply stopped
     */
    private void end(Throwable failure) {
        if (packets != null) {
            if (failure == null) {
                packets.finish();
            } else {
                packets.fail(failure);
            }
            return;
        }
        framesLock.lock();
        try {
            var current = frames;
            if (current != null) {
                current.exchange().finish(failure);
            } else {
                ended = true;
                endFailure = failure;
            }
            framesReady.signalAll();
        } finally {
            framesLock.unlock();
        }
    }

    /**
     * Returns the chosen mode.
     *
     * @return the offer's size, rate and pixel format family
     */
    CaptureMode mode() {
        var chosen = offer.offer();
        return new CaptureMode(chosen.width(), chosen.height(), chosen.rate(), chosen.format().family());
    }

    @Override
    public CaptureDevice.Camera device() {
        return camera;
    }

    @Override
    public int width() {
        return offer.offer().width() & ~1;
    }

    @Override
    public int height() {
        return offer.offer().height() & ~1;
    }

    @Override
    public CameraControls controls() {
        return NativeCameraControls.none();
    }

    @Override
    public Frame read() throws CaptureException, InterruptedException {
        readLock.lockInterruptibly();
        try {
            var current = awaitFrames();
            if (current == null) {
                return null;
            }
            while (true) {
                var raw = current.exchange().take();
                if (raw == null) {
                    return null;
                }
                var picture = current.converter().convert(raw.data(), raw.length());
                if (picture != null) {
                    unusable = 0;
                    return new Frame(picture, raw.timestampMicros());
                }
                if (++unusable >= MAX_UNUSABLE_FRAMES) {
                    throw new CaptureException.DeviceFailure("convert camera frame", "the camera " + camera.name()
                            + " delivered " + unusable + " consecutive frames that cannot be converted");
                }
            }
        } finally {
            readLock.unlock();
        }
    }

    /**
     * Waits until the first buffer fixed the layout of the frames.
     *
     * @return the frames, or {@code null} when the session closed or the stream ended first
     * @throws CaptureException if the stream failed first
     * @throws InterruptedException if the thread is interrupted while it waits for the camera
     */
    private Frames awaitFrames() throws CaptureException, InterruptedException {
        framesLock.lockInterruptibly();
        try {
            while (frames == null && !ended && !closed) {
                framesReady.await();
            }
            if (frames != null) {
                return closed ? null : frames;
            }
            if (endFailure != null && !closed) {
                throw Native.raise(endFailure);
            }
            return null;
        } finally {
            framesLock.unlock();
        }
    }

    @Override
    public void close() {
        framesLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            var current = frames;
            if (current != null) {
                current.exchange().close();
            }
            framesReady.signalAll();
        } finally {
            framesLock.unlock();
        }
        if (packets != null) {
            packets.close();
        }
        graph.stop();
        if (!stream.equals(MemorySegment.NULL)) {
            PipeWire.streamDestroy(stream);
        }
        graph.close();
        arena.close();
    }
}

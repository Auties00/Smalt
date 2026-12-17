package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureArea;
import com.github.auties00.smalt.capture.internal.CaptureLimits;
import com.github.auties00.smalt.capture.internal.FrameExchange;
import com.github.auties00.smalt.capture.internal.FramePacing;
import com.github.auties00.smalt.capture.internal.Native;
import com.github.auties00.smalt.capture.internal.Pictures;
import com.github.auties00.smalt.capture.internal.convert.ConversionKernel;
import com.github.auties00.smalt.capture.internal.convert.RgbLayout;
import com.github.auties00.smalt.capture.internal.convert.YuvCoefficients;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ColorInfo;
import com.github.auties00.smalt.image.YuvPicture;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Captures a screen or a window of a Wayland session through the screen cast portal and PipeWire.
 *
 * <p>Opening starts a cast ({@link ScreenCastPortal}), during which the desktop may ask the user which
 * monitor or window to share, unless the options carry the restore token of a share it remembers,
 * connects to PipeWire with the descriptor the portal returned, and connects a
 * consumer stream to the shared node, offering raw video in the 4-byte R'G'B' layouts at up to the
 * requested rate. Shared memory is preferred, since reading graphics memory from the processor can
 * be slow; a producer that shares none may send linear DMA-BUFs ({@code DRM_FORMAT_MOD_LINEAR}),
 * which {@link ScreenCastBuffer} maps and reads. Every buffer is converted to BT.709 limited-range
 * 4:2:0 on the PipeWire loop's thread and handed to the reader through a {@link FrameExchange}, which
 * repeats the newest frame at the requested rate while the screen does not change (screen casts send
 * frames only on damage). Opening waits until the format is negotiated, so the session's size is the
 * size of the shared monitor or window, or of the part of the options' region on it; a later change of
 * the source's size is scaled to that size. A window the user picked is reported as a
 * {@link CaptureDevice.Window} named after its PipeWire node ({@link #PICKED_WINDOW_PREFIX}), with the
 * negotiated size and no title, which the portal does not tell. The pointer is shown when the options ask for it
 * and the portal can provide it: embedded in the frames, or, when the portal offers only that, drawn here
 * from the buffers' metadata ({@link ScreenCastCursor}).
 *
 * <p>The session manager must link the stream to the shared node and no other ({@link PipeWire#ONLY_TARGET}): its
 * default video source would be another screen or the user's camera. The cast ends when the compositor stops the stream
 * (the monitor was unplugged, or the user revoked the share): {@link #read()} then returns {@code null}.
 */
final class PortalScreenSession implements VideoCaptureSession {
    /**
     * The prefix of the identifier of a window the user picked in the portal's dialog, followed by the
     * PipeWire node of its stream.
     */
    static final String PICKED_WINDOW_PREFIX = "wayland-portal-window:";

    /**
     * The highest frame rate requested.
     */
    private static final int MAX_RATE = 1_000;

    /**
     * How long the format negotiation may take.
     */
    private static final int FORMAT_TIMEOUT_SECONDS = 15;

    /**
     * How long the session manager may report the shared node missing: the compositor creates the node for the
     * cast, and the session manager prepares it while the stream already connects.
     */
    private static final long NODE_TIMEOUT_NANOS = 3_000_000_000L;

    /**
     * The pause before the stream connects again to a node reported missing, in milliseconds.
     */
    private static final int NODE_RETRY_MILLIS = 50;

    /**
     * The {@code spa_video_format} ids offered, preferred first: {@code BGRx}, {@code BGRA},
     * {@code RGBx}, {@code RGBA}, {@code xRGB}, {@code ARGB}, {@code xBGR}, {@code ABGR}.
     */
    static final List<Integer> FORMATS = List.of(8, 12, 7, 11, 9, 13, 10, 14);

    /**
     * The memory types accepted for a format without a modifier.
     */
    static final int SHARED_MEMORY_TYPES = 1 << PipeWire.DATA_MEM_PTR | 1 << PipeWire.DATA_MEM_FD;

    /**
     * The memory type accepted for a format with a modifier.
     */
    static final int DMA_BUF_TYPES = 1 << PipeWire.DATA_DMA_BUF;

    /**
     * The layout of {@code RGBx} and {@code RGBA} pixels.
     */
    private static final RgbLayout RGBX = new RgbLayout(0, 1, 2);

    /**
     * The layout of {@code xRGB} and {@code ARGB} pixels.
     */
    private static final RgbLayout XRGB = new RgbLayout(1, 2, 3);

    /**
     * The layout of {@code xBGR} and {@code ABGR} pixels.
     */
    private static final RgbLayout XBGR = new RgbLayout(3, 2, 1);

    /**
     * The device, set once the format is negotiated when the user picks it.
     */
    private volatile CaptureDevice device;

    /**
     * The source named in failures.
     */
    private final String what;

    /**
     * The cast, closed after the stream.
     */
    private final ScreenCastPortal.Cast cast;

    /**
     * The options.
     */
    private final ScreenCaptureOptions options;

    /**
     * The arena of the stream's callbacks, hook and parameters, closed after the loop stopped.
     */
    private final Arena arena = Arena.ofShared();

    /**
     * The PipeWire thread loop.
     */
    private final MemorySegment loop;

    /**
     * The PipeWire context.
     */
    private MemorySegment context = MemorySegment.NULL;

    /**
     * The consumer stream.
     */
    private MemorySegment stream = MemorySegment.NULL;

    /**
     * The row kernel.
     */
    private final ConversionKernel kernel = ConversionKernel.INSTANCE;

    /**
     * The negotiated format; written by the loop's thread with its lock held.
     */
    private volatile SpaPod.VideoFormat format;

    /**
     * Whether the stream failed or was disconnected; written by the loop's thread.
     */
    private volatile boolean ended;

    /**
     * The first error of the stream, or {@code null}; written by the loop's thread. The session manager removes a
     * stream it reported an error to, which disconnects it.
     */
    private volatile String error;

    /**
     * The exchange, or {@code null} until the format is known.
     */
    private volatile FrameExchange exchange;

    /**
     * The {@link System#nanoTime()} reading at which timestamp zero falls, set with {@link #exchange}.
     */
    private volatile long originNanos;

    /**
     * The area of the frames captured at the negotiated size; used by the loop's thread.
     */
    private CaptureArea area;

    /**
     * The reader of the stream's buffers, which keeps the pixels of the last frame; used by the
     * loop's thread until the loop stopped.
     */
    private final ScreenCastBuffer frames;

    /**
     * The picture a frame of another size than the session's is converted into; used by the loop's
     * thread.
     */
    private YuvPicture scratch;

    /**
     * Whether the session is closed; guarded by {@link #lock}.
     */
    private boolean closed;

    /**
     * Serializes the close.
     */
    private final Object lock = new Object();

    /**
     * Creates the loop of a cast.
     */
    private PortalScreenSession(CaptureDevice device, ScreenCastPortal.Cast cast, ScreenCaptureOptions options)
            throws CaptureException.DeviceFailure {
        this.device = device;
        this.what = device == null ? "the shared window" : "the shared screen";
        this.cast = cast;
        this.options = options;
        this.frames = new ScreenCastBuffer(new DmaBufMapper(new Posix(), arena),
                cast.cursorMode() == ScreenCastPortal.CURSOR_METADATA ? new ScreenCastCursor() : null);
        this.loop = PipeWire.loopNew("smalt-pipewire");
        if (loop.equals(MemorySegment.NULL)) {
            throw new CaptureException.DeviceFailure("pw_thread_loop_new", "cannot create a PipeWire loop");
        }
    }

    /**
     * Opens a capture of a screen or window through the portal.
     *
     * @param device the screen the session reports, or {@code null} for the window the user picks,
     * which is described once its format is negotiated
     * @param sourceType {@link ScreenCastPortal#SOURCE_MONITOR} or {@link ScreenCastPortal#SOURCE_WINDOW}
     * @param options the rate, region, pointer and persistence settings
     * @return the session
     * @throws CaptureException.Unsupported if PipeWire, the session bus or the portal is missing, or the
     * producer chose a format this session does not convert
     * @throws CaptureException if the user cancels the share, the stream fails, or no format offered
     * here matches the producer's, as with a producer of only tiled DMA-BUFs
     * @throws InterruptedException if the thread is interrupted while it waits for the portal
     */
    static PortalScreenSession open(CaptureDevice device, long sourceType, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        if (!PipeWire.available()) {
            throw new CaptureException.Unsupported("screen cast",
                    "Wayland screen capture needs libpipewire-0.3.so.0");
        }
        var cast = ScreenCastPortal.start(selection(sourceType, options));
        PortalScreenSession session = null;
        try {
            session = new PortalScreenSession(device, cast, options);
            session.connect();
            return session;
        } catch (Throwable failure) {
            if (session != null) {
                session.close();
            } else {
                new Posix().close(cast.pipewire());
                cast.close();
            }
            throw failure;
        }
    }

    /**
     * Describes the share a set of options asks for.
     *
     * @param sourceType {@link ScreenCastPortal#SOURCE_MONITOR} or {@link ScreenCastPortal#SOURCE_WINDOW}
     * @param options the pointer and persistence settings
     * @return the selection
     */
    static ScreenCastPortal.Selection selection(long sourceType, ScreenCaptureOptions options) {
        var persistMode = switch (options.persistence()) {
            case NONE -> ScreenCastPortal.PERSIST_NONE;
            case WHILE_RUNNING -> ScreenCastPortal.PERSIST_TRANSIENT;
            case UNTIL_REVOKED -> ScreenCastPortal.PERSIST_PERSISTENT;
        };
        return new ScreenCastPortal.Selection(sourceType, options.cursor(), persistMode, options.restoreToken().orElse(null));
    }

    /**
     * Connects the stream and waits for the format.
     */
    private void connect() throws CaptureException.DeviceFailure, CaptureException.Unsupported, InterruptedException {
        var lookup = MethodHandles.lookup();
        MemorySegment events;
        try {
            var linker = Native.LINKER;
            events = arena.allocate(PipeWire.STREAM_EVENTS);
            events.set(JAVA_INT, 0, PipeWire.VERSION_STREAM_EVENTS);
            events.set(ADDRESS, PipeWire.EVENTS_STATE_CHANGED, linker.upcallStub(lookup.findVirtual(PortalScreenSession.class,
                    "onState", MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, MemorySegment.class))
                    .bindTo(this), PipeWire.STATE_CHANGED, arena));
            events.set(ADDRESS, PipeWire.EVENTS_PARAM_CHANGED, linker.upcallStub(lookup.findVirtual(PortalScreenSession.class,
                    "onParam", MethodType.methodType(void.class, MemorySegment.class, int.class, MemorySegment.class))
                    .bindTo(this), PipeWire.PARAM_CHANGED, arena));
            events.set(ADDRESS, PipeWire.EVENTS_PROCESS, linker.upcallStub(lookup.findVirtual(PortalScreenSession.class,
                    "onProcess", MethodType.methodType(void.class, MemorySegment.class)).bindTo(this), PipeWire.PROCESS, arena));
            events.set(ADDRESS, PipeWire.EVENTS_REMOVE_BUFFER, linker.upcallStub(lookup.findVirtual(PortalScreenSession.class,
                    "onRemoveBuffer", MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class))
                    .bindTo(this), PipeWire.REMOVE_BUFFER, arena));
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
        var rate = FramePacing.atMost(options.frameRate(), MAX_RATE);
        var fps = (int) Math.max(1, Math.min(MAX_RATE, Math.ceil(rate.toDouble())));
        var shared = SpaPod.videoEnumFormat(FORMATS, cast.stream().width(), cast.stream().height(), fps);
        var dmaBuf = SpaPod.videoEnumFormat(FORMATS, cast.stream().width(), cast.stream().height(), fps,
                new long[]{SpaPod.MODIFIER_LINEAR});
        var params = pods(arena, shared, dmaBuf);
        PipeWire.lock(loop);
        try {
            context = PipeWire.contextNew(PipeWire.loopOf(loop));
            if (context.equals(MemorySegment.NULL)) {
                new Posix().close(cast.pipewire());
                throw new CaptureException.DeviceFailure("pw_context_new", "cannot create a PipeWire context");
            }
            var core = PipeWire.connect(context, cast.pipewire());
            if (core.equals(MemorySegment.NULL)) {
                throw new CaptureException.DeviceFailure("pw_context_connect_fd", "cannot connect to PipeWire through the portal");
            }
            if (PipeWire.loopStart(loop) < 0) {
                throw new CaptureException.DeviceFailure("pw_thread_loop_start", "cannot start the PipeWire loop");
            }
            var nodeDeadline = System.nanoTime() + NODE_TIMEOUT_NANOS;
            connect(core, events, params);
            while (format == null && ended && (error == null || PipeWire.targetMissing(error))
                    && System.nanoTime() < nodeDeadline) {
                PipeWire.streamDestroy(stream);
                stream = MemorySegment.NULL;
                PipeWire.unlock(loop);
                try {
                    Thread.sleep(NODE_RETRY_MILLIS);
                } finally {
                    PipeWire.lock(loop);
                }
                connect(core, events, params);
            }
            var negotiated = format;
            if (negotiated == null || ended) {
                throw new CaptureException.DeviceFailure("pw_stream_connect", what + " did not negotiate a format: "
                        + (error != null ? "the stream failed: " + error : ended ? "the stream was disconnected"
                        : "no format within " + FORMAT_TIMEOUT_SECONDS + " seconds"));
            }
            if (layout(negotiated.format()) == null || !negotiated.mappable()) {
                throw new CaptureException.Unsupported("screen cast format",
                        "the compositor chose the video format "
                        + negotiated.format() + (negotiated.mappable() ? ""
                        : " in DMA-BUF memory of modifier 0x" + Long.toHexString(negotiated.modifier())));
            }
            CaptureLimits.checkPicture(what, negotiated.width(), negotiated.height());
            area = CaptureArea.of(options, negotiated.width(), negotiated.height(), what);
            if (device == null) {
                device = new CaptureDevice.Window(PICKED_WINDOW_PREFIX + cast.stream().node(), "", "", cast.stream().x(),
                        cast.stream().y(), negotiated.width(), negotiated.height());
            }
            var output = options.outputSize().orElse(new ScreenCaptureOptions.Size(area.width(), area.height()));
            CaptureLimits.checkPicture("the output of the capture", output.width(), output.height());
            originNanos = System.nanoTime();
            exchange = new FrameExchange(output.width(), output.height(), ColorInfo.BT709_LIMITED,
                    FramePacing.periodNanos(rate), System::nanoTime, originNanos);
        } finally {
            PipeWire.unlock(loop);
        }
    }

    /**
     * Connects a stream to the shared node and waits until it has a format or failed; called with the loop's lock held.
     *
     * @param core the connection
     * @param events the stream's events
     * @param params the formats offered
     */
    private void connect(MemorySegment core, MemorySegment events, MemorySegment params)
            throws CaptureException.DeviceFailure, InterruptedException {
        ended = false;
        error = null;
        var properties = "media.type=Video media.category=Capture media.role=Screen " + PipeWire.ONLY_TARGET;
        var serial = cast.stream().serial();
        stream = PipeWire.streamNew(core, "smalt-screen",
                serial == 0 ? properties : properties + " target.object=" + Long.toUnsignedString(serial));
        if (stream.equals(MemorySegment.NULL)) {
            throw new CaptureException.DeviceFailure("pw_stream_new", "cannot create a PipeWire stream");
        }
        PipeWire.addListener(stream, arena.allocate(PipeWire.HOOK), events);
        var connected = PipeWire.connectStream(stream, cast.stream().node(), params, 2);
        if (connected < 0) {
            throw new CaptureException.DeviceFailure("pw_stream_connect", connected,
                    "cannot connect to the shared PipeWire node (" + connected + ")");
        }
        var deadline = System.nanoTime() + Duration.ofSeconds(FORMAT_TIMEOUT_SECONDS).toNanos();
        while (format == null && !ended && System.nanoTime() < deadline) {
            PipeWire.timedWait(loop, 1);
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
        }
    }

    /**
     * Copies pods into an array of pointers to them.
     *
     * @return the array, allocated with the pods in the arena
     */
    private static MemorySegment pods(Arena arena, byte[]... pods) {
        var pointers = arena.allocate(ADDRESS, pods.length);
        for (var index = 0; index < pods.length; index++) {
            var pod = arena.allocate(pods[index].length, 8);
            MemorySegment.copy(pods[index], 0, pod, JAVA_BYTE, 0, pods[index].length);
            pointers.setAtIndex(ADDRESS, index, pod);
        }
        return pointers;
    }

    /**
     * Returns the layout of a {@code spa_video_format} of 4-byte pixels.
     *
     * @param format the format id
     * @return the layout, or {@code null} for the formats this session does not convert
     */
    static RgbLayout layout(int format) {
        return switch (format) {
            case 7, 11 -> RGBX;
            case 8, 12 -> RgbLayout.BGRX;
            case 9, 13 -> XRGB;
            case 10, 14 -> XBGR;
            default -> null;
        };
    }

    /**
     * Receives a stream state change on the loop's thread.
     */
    private void onState(MemorySegment data, int old, int current, MemorySegment message) {
        try {
            if (current == PipeWire.STATE_ERROR || current == PipeWire.STATE_UNCONNECTED) {
                var reason = PipeWire.errorMessage(current, message);
                if (error == null) {
                    error = reason;
                }
                ended = true;
                var target = exchange;
                if (target != null) {
                    if (current == PipeWire.STATE_UNCONNECTED || PipeWire.targetMissing(reason)) {
                        target.finish();
                    } else {
                        target.fail(new CaptureException.DeviceFailure("pw_stream", "the screen cast failed: " + reason));
                    }
                }
            }
            PipeWire.signal(loop);
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Receives a negotiated parameter on the loop's thread.
     */
    private void onParam(MemorySegment data, int id, MemorySegment param) {
        try {
            if (id == SpaPod.PARAM_FORMAT && !param.equals(MemorySegment.NULL)) {
                var parsed = SpaPod.readVideoFormat(param.reinterpret(64 * 1024 + 8));
                if (parsed != null) {
                    if (format != null && format.format() != parsed.format()) {
                        frames.forgetFrame();
                    }
                    answer(parsed);
                    format = parsed;
                }
            }
            PipeWire.signal(loop);
        } catch (Throwable ignored) {
            // a malformed parameter leaves the format unknown; the open times out
        }
    }

    /**
     * Tells the stream which buffers a negotiated format takes, and that the buffers should carry the
     * pointer in a metadata cast.
     */
    private void answer(SpaPod.VideoFormat negotiated) {
        var buffers = SpaPod.buffers(negotiated.dmaBuf() ? DMA_BUF_TYPES : SHARED_MEMORY_TYPES);
        try (var scope = Arena.ofConfined()) {
            if (cast.cursorMode() == ScreenCastPortal.CURSOR_METADATA) {
                var meta = SpaPod.cursorMeta(ScreenCastCursor.metaSize(64), ScreenCastCursor.metaSize(1),
                        ScreenCastCursor.metaSize(ScreenCastCursor.MAX_SIDE));
                PipeWire.updateParams(stream, pods(scope, buffers, meta), 2);
            } else {
                PipeWire.updateParams(stream, pods(scope, buffers), 1);
            }
        }
    }

    /**
     * Releases what the session holds of a buffer the stream dropped, on the thread of the stream's
     * owner.
     */
    private void onRemoveBuffer(MemorySegment data, MemorySegment buffer) {
        try {
            frames.remove(buffer);
        } catch (Throwable ignored) {
            // a failure must not unwind into the native loop
        }
    }

    /**
     * Converts the newest filled buffer on the loop's thread and returns every buffer.
     */
    private void onProcess(MemorySegment data) {
        try {
            var newest = MemorySegment.NULL;
            while (true) {
                var buffer = PipeWire.dequeue(stream);
                if (buffer.equals(MemorySegment.NULL)) {
                    break;
                }
                if (!frames.inspect(buffer)) {
                    PipeWire.queue(stream, buffer);
                    continue;
                }
                if (!newest.equals(MemorySegment.NULL)) {
                    PipeWire.queue(stream, newest);
                }
                newest = buffer;
            }
            try {
                convert(newest);
            } finally {
                if (!newest.equals(MemorySegment.NULL)) {
                    PipeWire.queue(stream, newest);
                }
            }
        } catch (Throwable failure) {
            var target = exchange;
            if (target != null) {
                target.fail(failure);
            }
        }
    }

    /**
     * Converts a frame into the exchange.
     *
     * @param buffer the {@code pw_buffer} with new pixels, or {@link MemorySegment#NULL} to show the
     * last pixels with a pointer that changed
     */
    private void convert(MemorySegment buffer) throws CaptureException.DeviceFailure, CaptureException.Unsupported {
        var target = exchange;
        var current = format;
        if (target == null || current == null) {
            return;
        }
        var width = current.width();
        var height = current.height();
        if (!frames.read(buffer, width, height)) {
            return;
        }
        var layout = layout(current.format());
        var picture = target.acquire();
        var region = area;
        if (region == null || width < region.x() + region.width() || height < region.y() + region.height()) {
            region = CaptureArea.of(options, width, height, what);
        }
        var out = picture;
        if (region.width() != picture.width() || region.height() != picture.height()) {
            scratch = Pictures.reuse(scratch, region.width(), region.height(), picture.color());
            out = scratch;
        }
        var coefficients = YuvCoefficients.BT709_LIMITED;
        var chromaWidth = region.width() / 2;
        frames.drawCursor(width, height, layout);
        var pixels = frames.pixels();
        var stride = frames.stride();
        for (var row = 0; row < region.height(); row += 2) {
            var upper = (region.y() + row) * stride + 4 * region.x();
            var lower = upper + stride;
            kernel.rgbToLuma(pixels, upper, region.width(), layout, coefficients, out.y(), row * out.yStride());
            kernel.rgbToLuma(pixels, lower, region.width(), layout, coefficients, out.y(), (row + 1) * out.yStride());
            kernel.rgbToChroma(pixels, upper, lower, chromaWidth, layout, coefficients, out.u(), out.v(),
                    (row / 2) * out.uvStride());
        }
        frames.eraseCursor();
        if (out != picture) {
            Pictures.fit(out, picture);
        }
        target.publish(picture, target.micros(System.nanoTime()));
    }

    /**
     * {@return the {@link System#nanoTime()} reading at which timestamp zero falls}
     */
    long originNanos() {
        return originNanos;
    }

    @Override
    public CaptureDevice device() {
        return device;
    }

    /**
     * {@inheritDoc}
     *
     * @implNote This implementation returns the {@code restore_token} the portal answered
     * {@code Start} with.
     */
    @Override
    public Optional<String> restoreToken() {
        return Optional.ofNullable(cast.restoreToken());
    }

    @Override
    public int width() {
        return exchange.width();
    }

    @Override
    public int height() {
        return exchange.height();
    }

    /**
     * Returns how the pointer reaches the frames.
     *
     * @return the cursor mode the cast runs in
     */
    long cursorMode() {
        return cast.cursorMode();
    }

    /**
     * Returns whether the stream's buffers are DMA-BUFs.
     *
     * @return whether the negotiated format has a modifier
     */
    boolean dmaBuf() {
        return format.dmaBuf();
    }

    /**
     * Returns the shared stream the portal reported.
     *
     * @return the stream
     */
    ScreenCastPortal.Stream shared() {
        return cast.stream();
    }

    @Override
    public Frame read() throws CaptureException, InterruptedException {
        var current = exchange;
        return current == null ? null : current.take();
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
        }
        var current = exchange;
        if (current != null) {
            current.close();
        }
        PipeWire.loopStop(loop);
        if (!stream.equals(MemorySegment.NULL)) {
            PipeWire.streamDestroy(stream);
        }
        if (!context.equals(MemorySegment.NULL)) {
            PipeWire.contextDestroy(context);
        }
        PipeWire.loopDestroy(loop);
        frames.close();
        arena.close();
        cast.close();
    }
}

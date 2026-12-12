package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.CaptureArea;
import com.github.auties00.smalt.capture.internal.FramePacing;
import com.github.auties00.smalt.capture.internal.PictureExchange;
import com.github.auties00.smalt.capture.internal.audio.RateConverter;
import com.github.auties00.smalt.capture.internal.audio.RingCaptureSession;
import com.github.auties00.smalt.capture.internal.audio.StreamPlan;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.YuvPicture;
import com.github.auties00.smalt.track.Rational;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static java.lang.foreign.ValueLayout.ADDRESS;

/**
 * Captures a display or a window with ScreenCaptureKit (macOS 12.3 and later).
 *
 * <p>Opening a screen checks the Screen Recording permission, finds the display among the
 * {@code SCShareableContent} displays, and starts an {@code SCStream} over an
 * {@code SCContentFilter} of the whole display without the windows the options leave out
 * ({@code initWithDisplay:excludingWindows:}); opening a window finds it among the content's windows and
 * filters on that window alone ({@code initWithDesktopIndependentWindow:}), so other windows never cover
 * it. The stream is configured for the output size of the options or else the pixel size of the captured
 * area, so that the system scales (with a {@code sourceRect} in points for a region), the cursor drawn as
 * the options ask, and a minimum frame interval of one frame at the requested rate. An 8-bit session asks
 * for NV12 ({@code '420v'}) output converted by the system with the BT.709 matrix in the sRGB color
 * space; a high-dynamic-range session (macOS 15) asks for the HDR range of the display
 * ({@code SCCaptureDynamicRangeHDRLocalDisplay}) in 10-bit biplanar 4:2:0 ({@code 'x420'}) with the
 * BT.2020 matrix in the {@code kCGColorSpaceITUR_2100_PQ} color space.
 * ScreenCaptureKit sends a frame only when the display changes, so the session repeats the last
 * frame when none arrives within a frame interval, keeping the requested rate. Frames whose
 * {@code SCStreamFrameInfoStatus} is not complete are skipped. A stream stopped by the user ends
 * the session; a stream stopped by an error fails a screen session and ends a window session, whose
 * window was closed.
 *
 * <p>With sound (macOS 13), the same stream captures the audio of its content
 * ({@code capturesAudio}, and for a screen {@code excludesCurrentProcessAudio} as the options ask) on a
 * second serial queue, as 32-bit float buffers at the rate (8, 16, 24 or 48 kHz, else 48 kHz converted)
 * and channel count (one or two, else two mixed to the requested count) of the audio options; the
 * session's {@link #audio()} delivers it, timed from the buffers' presentation times on the frames'
 * clock.
 *
 * @param <P> the kind of picture
 * @param <F> the kind of frame
 */
abstract sealed class MacStreamSession<P extends Picture, F> extends MacCaptureSession<P, F> implements DelegateSink
        permits MacStreamSession.Sdr, MacStreamSession.Hdr {
    /**
     * How long starting the stream may take.
     */
    private static final long START_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(15);

    /**
     * How long stopping the stream may take.
     */
    private static final long STOP_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis(5);

    /**
     * The highest frame rate a session paces itself at; higher requests are served at this rate.
     */
    private static final int MAX_RATE = 1_000;

    /**
     * The audio rates ScreenCaptureKit captures at.
     */
    private static final List<Integer> AUDIO_RATES = List.of(8_000, 16_000, 24_000, 48_000);

    /**
     * The audio rate when the options ask for another one, and the default.
     */
    private static final int DEFAULT_AUDIO_RATE = 48_000;

    /**
     * The most channels ScreenCaptureKit captures, and the default.
     */
    private static final int MAX_AUDIO_CHANNELS = 2;

    /**
     * The most buffers of an audio {@code AudioBufferList} read.
     */
    private static final int MAX_AUDIO_BUFFERS = 16;

    /**
     * The bridge serving the delegate and the completion handlers.
     */
    final ObjcBridge bridge;

    /**
     * The key of this session in the bridge.
     */
    private final long key;

    /**
     * The reader copying pixel buffers.
     */
    final PixelBufferReader reader;

    /**
     * The mapping from capture times to session timestamps, set when capture starts.
     */
    private volatile CaptureClock clock;

    /**
     * The retained {@code SCShareableContent}, or {@code NULL}.
     */
    private MemorySegment content;

    /**
     * The owned {@code SCContentFilter}, or {@code NULL}.
     */
    private MemorySegment filter;

    /**
     * The owned {@code SCStreamConfiguration}, or {@code NULL}.
     */
    private MemorySegment configuration;

    /**
     * The owned {@code SCStream}, or {@code NULL}.
     */
    private MemorySegment stream;

    /**
     * The owned delegate instance, or {@code NULL}.
     */
    private MemorySegment delegate;

    /**
     * The owned serial queue receiving the frames, or {@code NULL}.
     */
    private MemorySegment queue;

    /**
     * The owned serial queue receiving the audio, or {@code NULL}.
     */
    private MemorySegment audioQueue;

    /**
     * Whether the delegate was added as a screen output.
     */
    private boolean outputAdded;

    /**
     * Whether the delegate was added as an audio output.
     */
    private boolean audioOutputAdded;

    /**
     * Whether starting the stream was requested, so that it must be stopped.
     */
    private boolean started;

    /**
     * Whether the session captures a window rather than a display.
     */
    private final boolean window;

    /**
     * The audio session, or {@code null} without sound.
     */
    private volatile RingCaptureSession sound;

    /**
     * The channel conversion of the audio buffers, used on the audio queue.
     */
    private TapFrames audioFrames;

    /**
     * The rate conversion of the audio buffers, used on the audio queue.
     */
    private RateConverter audioRate;

    /**
     * The arena of {@link #audioList} and {@link #audioBlock}, or {@code null}.
     */
    private Arena audioArena;

    /**
     * The {@code AudioBufferList} an audio buffer is read into.
     */
    private MemorySegment audioList;

    /**
     * The slot receiving the retained block buffer of an audio buffer.
     */
    private MemorySegment audioBlock;

    /**
     * Creates a session.
     *
     * @param source the screen or window
     * @param exchange the exchange of the pictures, of the delivered size
     * @param originNanos the {@link System#nanoTime()} reading at which timestamp zero falls
     */
    private MacStreamSession(ObjcBridge bridge, CaptureDevice source, PictureExchange<P, F> exchange, long originNanos) {
        super(source, exchange, originNanos);
        this.window = source instanceof CaptureDevice.Window;
        this.bridge = bridge;
        this.reader = new PixelBufferReader();
        this.key = bridge.register(this);
        this.content = MemorySegment.NULL;
        this.filter = MemorySegment.NULL;
        this.configuration = MemorySegment.NULL;
        this.stream = MemorySegment.NULL;
        this.delegate = MemorySegment.NULL;
        this.queue = MemorySegment.NULL;
        this.audioQueue = MemorySegment.NULL;
    }

    /**
     * Creates the session of a source once its delivered size is known.
     *
     * @param <S> the kind of session
     */
    @FunctionalInterface
    private interface Factory<S extends MacStreamSession<?, ?>> {
        /**
         * Creates the session.
         *
         * @param source the screen or window
         * @param width the picture width, even
         * @param height the picture height, even
         * @param frameRate the frames per second
         * @return the session, not started
         * @throws CaptureException.Unsupported if the device cannot deliver the format asked for
         */
        S create(CaptureDevice source, int width, int height, Rational frameRate) throws CaptureException.Unsupported;
    }

    /**
     * Opens a screen in 8 bits.
     *
     * <p>Runs on a platform thread inside an autorelease pool.
     *
     * @param options the capture options
     * @return the running session
     * @throws CaptureException if the permission is missing, the screen or a left-out window is gone, or
     * the stream does not start
     * @throws CaptureException.Unsupported if the captured area is smaller than 2x2 pixels, or the sound is
     * asked for before macOS 13
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    static Sdr open(ObjcBridge bridge, CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        return openScreen(bridge, screen, options, (source, width, height, rate) -> {
            var origin = System.nanoTime();
            return new Sdr(bridge, source, exchange(width, height, FramePacing.periodNanos(rate), origin), origin);
        });
    }

    /**
     * Opens a screen in high dynamic range.
     *
     * <p>Runs on a platform thread inside an autorelease pool.
     *
     * @param options the capture options
     * @return the running session
     * @throws CaptureException if the permission is missing, the screen or a left-out window is gone, or
     * the stream does not start
     * @throws CaptureException.Unsupported if this macOS is older than 15, the captured area is smaller than
     * 2x2 pixels, or the sound is asked for before macOS 13
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    static Hdr openHdr(ObjcBridge bridge, CaptureDevice.Screen screen, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        return openScreen(bridge, screen, options, (source, width, height, rate) -> {
            var origin = System.nanoTime();
            return new Hdr(bridge, source, hdrExchange(width, height, FramePacing.periodNanos(rate), origin), origin);
        });
    }

    /**
     * Opens a screen.
     *
     * @param options the capture options
     * @param factory creates the session
     * @return the running session
     */
    private static <S extends MacStreamSession<?, ?>> S openScreen(ObjcBridge bridge, CaptureDevice.Screen screen,
                                                                   ScreenCaptureOptions options, Factory<S> factory)
            throws CaptureException, InterruptedException {
        MacDisplays.requireCapturePermission();
        var displayId = MacDisplays.displayId(screen);
        var area = CaptureArea.of(options, screen.width(), screen.height(), "the screen " + screen.name());
        var bounds = CoreGraphics.bounds(displayId);
        var scale = bounds[2] > 0 ? screen.width() / bounds[2] : 1;
        var rate = FramePacing.atMost(options.frameRate(), MAX_RATE);
        var output = options.outputSize().orElse(new ScreenCaptureOptions.Size(area.width(), area.height()));
        var created = factory.create(screen, output.width(), output.height(), rate);
        MacStreamSession<?, ?> session = created;
        try {
            session.content = MacWindows.content(bridge);
            var display = find(session.content, displayId);
            if (ObjC.isNull(display)) {
                throw new CaptureException.DeviceUnavailable("the screen " + screen.name() + " is not available for capture");
            }
            var excluded = excludedWindows(session.content, options.excludedWindows());
            session.filter = ObjC.id(ObjC.id(ScreenCaptureKit.CONTENT_FILTER, ObjC.ALLOC), ScreenCaptureKit.INIT_WITH_DISPLAY,
                    display, excluded);
            session.start(rate, options, area, screen.width(), screen.height(), scale);
            return created;
        } catch (Throwable failure) {
            session.close();
            throw failure;
        }
    }

    /**
     * Opens a window.
     *
     * <p>Runs on a platform thread inside an autorelease pool.
     *
     * @param options the capture options
     * @return the running session
     * @throws CaptureException if the permission is missing, the window is gone, or the stream does not
     * start
     * @throws CaptureException.Unsupported if the captured area is smaller than 2x2 pixels, or the sound is
     * asked for before macOS 13
     * @throws InterruptedException if the thread is interrupted while it waits for the source
     */
    static Sdr open(ObjcBridge bridge, CaptureDevice.Window window, ScreenCaptureOptions options)
            throws CaptureException, InterruptedException {
        MacDisplays.requireCapturePermission();
        int windowId;
        try {
            windowId = Integer.parseUnsignedInt(window.id());
        } catch (NumberFormatException invalid) {
            throw new CaptureException.DeviceUnavailable("the window " + window.name() + " is not a macOS window");
        }
        var content = MacWindows.content(bridge);
        MacStreamSession<?, ?> session = null;
        try {
            var found = MacWindows.find(content, windowId);
            if (ObjC.isNull(found)) {
                throw new CaptureException.DeviceUnavailable("the window " + window.name() + " no longer exists");
            }
            var frame = ObjC.rect(found, ScreenCaptureKit.FRAME);
            var scale = MacWindows.scale(MacWindows.displays(), frame[0] + frame[2] / 2, frame[1] + frame[3] / 2);
            var width = (int) Math.min(Integer.MAX_VALUE, Math.round(frame[2] * scale));
            var height = (int) Math.min(Integer.MAX_VALUE, Math.round(frame[3] * scale));
            var area = CaptureArea.of(options, width, height, "the window " + window.name());
            var rate = FramePacing.atMost(options.frameRate(), MAX_RATE);
            var output = options.outputSize().orElse(new ScreenCaptureOptions.Size(area.width(), area.height()));
            var origin = System.nanoTime();
            var created = new Sdr(bridge, window, exchange(output.width(), output.height(), FramePacing.periodNanos(rate),
                    origin), origin);
            session = created;
            session.content = content;
            content = MemorySegment.NULL;
            session.filter = ObjC.id(ObjC.id(ScreenCaptureKit.CONTENT_FILTER, ObjC.ALLOC), ScreenCaptureKit.INIT_WITH_WINDOW,
                    found);
            session.start(rate, options, area, width, height, scale);
            return created;
        } catch (Throwable failure) {
            if (session != null) {
                session.close();
            }
            ObjC.release(content);
            throw failure;
        }
    }

    /**
     * Returns the {@code NSArray} of the {@code SCWindow}s a screen capture leaves out.
     *
     * @param content the shareable content
     * @param windows the windows to leave out
     * @return the autoreleased array
     * @throws CaptureException if a window is not a macOS window or no longer exists
     */
    private static MemorySegment excludedWindows(MemorySegment content, List<CaptureDevice.Window> windows)
            throws CaptureException.DeviceUnavailable {
        if (windows.isEmpty()) {
            return ObjC.id(ScreenCaptureKit.NS_ARRAY, ScreenCaptureKit.ARRAY);
        }
        try (var arena = Arena.ofConfined()) {
            var objects = arena.allocate(ADDRESS, windows.size());
            for (var index = 0; index < windows.size(); index++) {
                var window = windows.get(index);
                int windowId;
                try {
                    windowId = Integer.parseUnsignedInt(window.id());
                } catch (NumberFormatException invalid) {
                    throw new CaptureException.DeviceUnavailable("the window " + window.name() + " is not a macOS window");
                }
                var found = MacWindows.find(content, windowId);
                if (ObjC.isNull(found)) {
                    throw new CaptureException.DeviceUnavailable("the window " + window.name() + " no longer exists");
                }
                objects.setAtIndex(ADDRESS, index, found);
            }
            return ObjC.idWithArray(ScreenCaptureKit.NS_ARRAY, ScreenCaptureKit.ARRAY_WITH_OBJECTS, objects, windows.size());
        }
    }

    /**
     * Sets the pixel format, color matrix, color space and dynamic range of the stream.
     *
     * @param configuration the {@code SCStreamConfiguration}
     * @throws CaptureException.Unsupported if this macOS cannot capture in that format
     */
    abstract void configureFormat(MemorySegment configuration) throws CaptureException.Unsupported;

    /**
     * Copies a captured pixel buffer into a picture of the exchange.
     *
     * @param image the {@code CVPixelBufferRef}
     * @param target the picture to fill
     * @return the filled picture, or {@code null} when the buffer could not be read
     */
    abstract P readImage(MemorySegment image, P target) throws MediaException.LimitExceeded, MediaException.Unsupported,
            MediaException.CapacityExceeded, CaptureException.DeviceFailure;

    /**
     * Configures the stream, adds the delegate as its outputs and starts it.
     *
     * @param frameRate the frames per second
     * @param options the capture options
     * @param area the captured area, in pixels
     * @param sourceWidth the source's width in pixels
     * @param sourceHeight the source's height in pixels
     * @param scale the pixels per point of the source
     */
    private void start(Rational frameRate, ScreenCaptureOptions options, CaptureArea area, int sourceWidth,
                       int sourceHeight, double scale) throws CaptureException, InterruptedException {
        configuration = ObjC.newInstance(ScreenCaptureKit.STREAM_CONFIGURATION);
        if (ObjC.isNull(filter) || ObjC.isNull(configuration)) {
            throw new CaptureException.DeviceFailure(ObjC.isNull(filter) ? "SCContentFilter init" : "SCStreamConfiguration init",
                    "cannot configure the screen capture");
        }
        ObjC.callWithLong(configuration, ScreenCaptureKit.SET_WIDTH, width());
        ObjC.callWithLong(configuration, ScreenCaptureKit.SET_HEIGHT, height());
        ObjC.callWithTime(configuration, ScreenCaptureKit.SET_MINIMUM_FRAME_INTERVAL, CmTime.frameDuration(frameRate));
        ObjC.callWithBool(configuration, ScreenCaptureKit.SET_SHOWS_CURSOR, options.cursor());
        if (!area.covers(sourceWidth, sourceHeight)) {
            ObjC.callWithRect(configuration, ScreenCaptureKit.SET_SOURCE_RECT, area.x() / scale, area.y() / scale,
                    area.width() / scale, area.height() / scale);
        }
        configureFormat(configuration);
        if (options.capturesAudio()) {
            configureAudio(options);
        }
        queue = Dispatch.createSerialQueue();
        delegate = bridge.newDelegate(key);
        stream = ObjC.id(ObjC.id(ScreenCaptureKit.STREAM, ObjC.ALLOC), ScreenCaptureKit.INIT_WITH_FILTER, filter, configuration, delegate);
        if (ObjC.isNull(stream)) {
            throw new CaptureException.DeviceFailure("SCStream init", "cannot create the screen capture stream");
        }
        try (var arena = Arena.ofConfined()) {
            var error = arena.allocate(ADDRESS);
            outputAdded = ObjC.bool(stream, ScreenCaptureKit.ADD_STREAM_OUTPUT, delegate, ScreenCaptureKit.OUTPUT_SCREEN, queue, error);
            if (!outputAdded) {
                throw failure("addStreamOutput:type:sampleHandlerQueue:error:", "cannot receive the screen frames",
                        NsError.read(error.get(ADDRESS, 0)));
            }
            if (sound != null) {
                audioQueue = Dispatch.createSerialQueue();
                audioOutputAdded = ObjC.bool(stream, ScreenCaptureKit.ADD_STREAM_OUTPUT, delegate, ScreenCaptureKit.OUTPUT_AUDIO,
                        audioQueue, error);
                if (!audioOutputAdded) {
                    throw failure("addStreamOutput:type:sampleHandlerQueue:error:", "cannot receive the screen sound",
                            NsError.read(error.get(ADDRESS, 0)));
                }
            }
        }
        clock = new CaptureClock(CoreMedia.hostTime().toMicros(), exchange.micros(System.nanoTime()));
        // set before the request, so that a start completing after a timeout is still stopped
        started = true;
        var start = bridge.await(ObjcBridge.Handler.ERROR, START_TIMEOUT_MILLIS, "starting the screen capture",
                block -> ObjC.call(stream, ScreenCaptureKit.START_CAPTURE, block));
        if (start.error() != null) {
            throw failure("startCaptureWithCompletionHandler:", "cannot start the screen capture", start.error());
        }
    }

    /**
     * Asks the stream for the sound of its content and creates the audio session.
     *
     * @param options the capture options
     * @throws CaptureException.Unsupported if this macOS is older than 13
     */
    private void configureAudio(ScreenCaptureOptions options) throws CaptureException.Unsupported {
        if (!ObjC.bool(configuration, ScreenCaptureKit.RESPONDS_TO_SELECTOR, ScreenCaptureKit.SET_CAPTURES_AUDIO)) {
            throw new CaptureException.Unsupported("screen sound",
                    "ScreenCaptureKit captures sound from macOS 13");
        }
        var plan = StreamPlan.resolve(options.audioOptions(), DEFAULT_AUDIO_RATE, MAX_AUDIO_CHANNELS);
        var rate = AUDIO_RATES.contains(plan.sampleRate()) ? plan.sampleRate() : DEFAULT_AUDIO_RATE;
        var channels = Math.min(plan.channels(), MAX_AUDIO_CHANNELS);
        ObjC.callWithBool(configuration, ScreenCaptureKit.SET_CAPTURES_AUDIO, true);
        ObjC.callWithBool(configuration, ScreenCaptureKit.SET_EXCLUDES_CURRENT_PROCESS_AUDIO,
                !window && options.excludesCurrentProcessAudio());
        ObjC.callWithLong(configuration, ScreenCaptureKit.SET_SAMPLE_RATE, rate);
        ObjC.callWithLong(configuration, ScreenCaptureKit.SET_CHANNEL_COUNT, channels);
        audioFrames = new TapFrames(channels, plan.channels());
        audioRate = new RateConverter(rate, plan.sampleRate(), plan.channels());
        audioArena = Arena.ofShared();
        audioList = audioArena.allocate(8 + 16L * MAX_AUDIO_BUFFERS, 16);
        audioBlock = audioArena.allocate(ADDRESS);
        var source = device();
        var session = new RingCaptureSession(new AudioDevice.Output("screencapturekit:" + source.id(),
                "the sound of " + source.name(), false, List.of()), plan);
        // the stream of the picture carries the sound: closing the audio session alone only drops it
        session.attach(() -> {
        }, plan.latencyNanos());
        session.alignTo(originNanos);
        sound = session;
    }

    /**
     * {@return the audio session, or empty without sound}
     */
    public Optional<AudioCaptureSession> audio() {
        return Optional.ofNullable(sound);
    }

    /**
     * Finds the {@code SCDisplay} of a display.
     *
     * @param content the shareable content
     * @param displayId the display
     * @return the display, borrowed, or {@code NULL}
     */
    private static MemorySegment find(MemorySegment content, int displayId) {
        var displays = ObjC.id(content, ScreenCaptureKit.DISPLAYS);
        var count = ObjC.count(displays);
        for (var index = 0; index < count; index++) {
            var display = ObjC.element(displays, index);
            if (ObjC.unsignedInt(display, ScreenCaptureKit.DISPLAY_ID) == displayId) {
                return display;
            }
        }
        return MemorySegment.NULL;
    }

    /**
     * Builds the failure of a ScreenCaptureKit operation.
     *
     * @param operation the name of the failed call
     * @param message what failed
     * @param error the error ScreenCaptureKit reported, or {@code null}
     * @return the exception: the permission refusal for a declined share
     */
    static CaptureException failure(String operation, String message, NsError error) {
        if (error == null) {
            return new CaptureException.DeviceFailure(operation, message);
        }
        if (error.is(errorDomain(), ScreenCaptureKit.ERROR_USER_DECLINED)) {
            return MacDisplays.permissionDenied();
        }
        return error.toException(operation, message);
    }

    /**
     * {@return the ScreenCaptureKit error domain, or empty when the framework lacks it}
     */
    private static String errorDomain() {
        var domain = CoreFoundation.string(ScreenCaptureKit.ERROR_DOMAIN);
        return domain == null ? "" : domain;
    }

    /**
     * Returns whether a sample buffer carries a complete frame.
     *
     * @param sampleBuffer the sample buffer
     * @return {@code false} for the idle, blank and suspended statuses
     */
    private static boolean carriesFrame(MemorySegment sampleBuffer) {
        if (ObjC.isNull(ScreenCaptureKit.FRAME_STATUS_KEY)) {
            return true;
        }
        var attachments = CoreMedia.sampleAttachments(sampleBuffer);
        if (CoreFoundation.arrayCount(attachments) < 1) {
            return true;
        }
        var status = CoreFoundation.dictionaryValue(CoreFoundation.arrayValue(attachments, 0), ScreenCaptureKit.FRAME_STATUS_KEY);
        if (ObjC.isNull(status)) {
            return true;
        }
        var value = ObjC.integer(status, ScreenCaptureKit.INTEGER_VALUE);
        return value == ScreenCaptureKit.FRAME_COMPLETE || value == ScreenCaptureKit.FRAME_STARTED;
    }

    @Override
    public void sampleBuffer(MemorySegment sampleBuffer) throws MediaException.LimitExceeded,
            MediaException.Unsupported, MediaException.CapacityExceeded, CaptureException.DeviceFailure {
        var mapping = clock;
        if (mapping == null || exchange.isClosed() || !carriesFrame(sampleBuffer)) {
            return;
        }
        var image = CoreMedia.imageBuffer(sampleBuffer);
        if (ObjC.isNull(image)) {
            return;
        }
        var timestamp = mapping.timestamp(CoreMedia.presentationTime(sampleBuffer), exchange.micros(System.nanoTime()));
        var picture = readImage(image, exchange.acquire());
        if (picture != null) {
            exchange.publish(picture, timestamp);
        }
    }

    @Override
    public void audioSampleBuffer(MemorySegment sampleBuffer) {
        var mapping = clock;
        var session = sound;
        if (mapping == null || session == null || session.stopped() || exchange.isClosed()) {
            return;
        }
        if (!CoreMedia.audioBufferList(sampleBuffer, audioList, audioBlock)) {
            return;
        }
        try {
            var count = audioFrames.convert(audioList);
            if (count == 0) {
                return;
            }
            var micros = mapping.timestamp(CoreMedia.presentationTime(sampleBuffer), exchange.micros(System.nanoTime()));
            var captured = originNanos + micros * 1_000;
            if (audioRate.identity()) {
                session.deliver(audioFrames.output(), count, captured);
            } else {
                var produced = audioRate.convert(audioFrames.output(), count);
                session.deliver(audioRate.output(), produced, audioRate.outputNanos(captured));
            }
        } finally {
            CoreFoundation.release(audioBlock.get(ADDRESS, 0));
        }
    }

    @Override
    public void stopped(MemorySegment error) {
        var reason = NsError.read(error);
        if (window || reason == null || reason.is(errorDomain(), ScreenCaptureKit.ERROR_USER_STOPPED)) {
            exchange.finish();
            endSound(null);
        } else {
            var exception = failure("SCStream", "the screen capture stopped", reason);
            exchange.fail(exception);
            endSound(exception);
        }
    }

    @Override
    public void failed(Throwable failure) {
        exchange.fail(failure);
        endSound(failure);
    }

    /**
     * Ends the audio session with the stream.
     *
     * @param failure the failure the stream ended with, or {@code null}
     */
    private void endSound(Throwable failure) {
        var session = sound;
        if (session == null) {
            return;
        }
        if (failure != null) {
            session.fail(failure);
        }
        session.end();
    }

    @Override
    public void close() throws CaptureException {
        var session = sound;
        if (session != null) {
            session.close();
        }
        super.close();
    }

    @Override
    void release() {
        if (started) {
            try {
                bridge.await(ObjcBridge.Handler.ERROR, STOP_TIMEOUT_MILLIS, "stopping the screen capture",
                        block -> ObjC.call(stream, ScreenCaptureKit.STOP_CAPTURE, block));
            } catch (CaptureException timedOut) {
                // the stream is torn down below either way; late callbacks find no target
            } catch (InterruptedException interrupted) {
                // as after a timeout; the caller's next wait sees the interrupt
                Thread.currentThread().interrupt();
            }
        }
        try (var arena = Arena.ofConfined()) {
            if (outputAdded) {
                ObjC.bool(stream, ScreenCaptureKit.REMOVE_STREAM_OUTPUT, delegate, ScreenCaptureKit.OUTPUT_SCREEN, arena.allocate(ADDRESS));
            }
            if (audioOutputAdded) {
                ObjC.bool(stream, ScreenCaptureKit.REMOVE_STREAM_OUTPUT, delegate, ScreenCaptureKit.OUTPUT_AUDIO, arena.allocate(ADDRESS));
            }
        }
        if (!ObjC.isNull(queue)) {
            bridge.drain(queue);
        }
        if (!ObjC.isNull(audioQueue)) {
            bridge.drain(audioQueue);
        }
        bridge.unregister(key);
        bridge.detachDelegate(delegate);
        ObjC.release(stream);
        ObjC.release(delegate);
        ObjC.release(configuration);
        ObjC.release(filter);
        ObjC.release(content);
        Dispatch.release(queue);
        Dispatch.release(audioQueue);
        stream = MemorySegment.NULL;
        delegate = MemorySegment.NULL;
        configuration = MemorySegment.NULL;
        filter = MemorySegment.NULL;
        content = MemorySegment.NULL;
        queue = MemorySegment.NULL;
        audioQueue = MemorySegment.NULL;
        started = false;
        outputAdded = false;
        audioOutputAdded = false;
        endSound(null);
        if (audioArena != null) {
            audioArena.close();
            audioArena = null;
        }
    }

    /**
     * A ScreenCaptureKit session of 8-bit pictures.
     */
    static final class Sdr extends MacStreamSession<YuvPicture, VideoCaptureSession.Frame> implements VideoCaptureSession {
        private Sdr(ObjcBridge bridge, CaptureDevice source, PictureExchange<YuvPicture, VideoCaptureSession.Frame> exchange,
                    long originNanos) {
            super(bridge, source, exchange, originNanos);
        }

        @Override
        void configureFormat(MemorySegment configuration) {
            ObjC.callWithInt(configuration, ScreenCaptureKit.SET_PIXEL_FORMAT, FourCc.NV12_VIDEO_RANGE);
            ObjC.call(configuration, ScreenCaptureKit.SET_COLOR_MATRIX, CoreGraphics.YCBCR_MATRIX_709);
            ObjC.call(configuration, ScreenCaptureKit.SET_COLOR_SPACE_NAME, CoreGraphics.SRGB);
        }

        @Override
        YuvPicture readImage(MemorySegment image, YuvPicture target) throws CaptureException.DeviceFailure {
            return reader.read(image, target);
        }
    }

    /**
     * A ScreenCaptureKit session of 10-bit BT.2100 PQ pictures.
     */
    static final class Hdr extends MacStreamSession<Yuv16Picture, HdrCaptureSession.Frame> implements HdrCaptureSession {
        private Hdr(ObjcBridge bridge, CaptureDevice source, PictureExchange<Yuv16Picture, HdrCaptureSession.Frame> exchange,
                    long originNanos) {
            super(bridge, source, exchange, originNanos);
        }

        @Override
        public CaptureDevice.Screen device() {
            return (CaptureDevice.Screen) super.device();
        }

        @Override
        void configureFormat(MemorySegment configuration) throws CaptureException.Unsupported {
            if (!ObjC.bool(configuration, ScreenCaptureKit.RESPONDS_TO_SELECTOR, ScreenCaptureKit.SET_CAPTURE_DYNAMIC_RANGE)
                || ObjC.isNull(CoreGraphics.ITUR_2100_PQ)) {
                throw new CaptureException.Unsupported("HDR screen capture",
                        "ScreenCaptureKit captures in high dynamic"
                        + " range from macOS 15");
            }
            ObjC.callWithLong(configuration, ScreenCaptureKit.SET_CAPTURE_DYNAMIC_RANGE,
                    ScreenCaptureKit.DYNAMIC_RANGE_HDR_LOCAL_DISPLAY);
            ObjC.callWithInt(configuration, ScreenCaptureKit.SET_PIXEL_FORMAT, FourCc.X420_VIDEO_RANGE);
            ObjC.call(configuration, ScreenCaptureKit.SET_COLOR_MATRIX, CoreVideo.YCBCR_MATRIX_2020);
            ObjC.call(configuration, ScreenCaptureKit.SET_COLOR_SPACE_NAME, CoreGraphics.ITUR_2100_PQ);
        }

        @Override
        Yuv16Picture readImage(MemorySegment image, Yuv16Picture target) throws MediaException.LimitExceeded,
                MediaException.Unsupported, MediaException.CapacityExceeded, CaptureException.DeviceFailure {
            return reader.readHdr(image, target);
        }
    }
}

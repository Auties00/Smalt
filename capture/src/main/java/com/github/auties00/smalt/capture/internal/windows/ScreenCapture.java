package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.internal.CaptureArea;
import com.github.auties00.smalt.capture.internal.FramePacing;
import com.github.auties00.smalt.capture.internal.PictureExchange;
import com.github.auties00.smalt.capture.internal.PumpThread;
import com.github.auties00.smalt.capture.internal.ScreenAudio;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.Picture;
import com.github.auties00.smalt.internal.limits.LimitChecks;
import com.github.auties00.smalt.track.Rational;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Captures a monitor or a window at a fixed frame rate into the pictures of a {@link PictureExchange}: the
 * engine of {@link ScreenSession} (8-bit pictures) and {@link HdrScreenSession} (10-bit PQ pictures).
 *
 * <p>The capture owns a platform thread in the COM multithreaded apartment that uses physical pixel
 * coordinates, opens the preferred {@link ScreenGrabber} of the source (desktop duplication for a monitor,
 * Windows Graphics Capture for a window) or its fallback when that is unavailable or stops working (GDI,
 * {@code PrintWindow}), and wakes at the requested rate: at every tick it asks the grabber for the
 * source's image, publishing a new picture when the image changed and the previous picture again, with a
 * new timestamp, when it did not, so a reader receives frames at the requested pace even while nothing
 * moves. Ticks follow an absolute schedule; a capture thread that falls more than one tick behind skips
 * the missed ticks instead of bursting. Pictures have the options' output size, or else the size of the
 * captured area when the capture opened (the source, or the part of the options' region on it), cropped
 * to even dimensions; the grabbers scale the area to that size. The pointer is drawn unless the options
 * leave it out.
 *
 * <p>The capture also owns what the options add around the picture: the {@link ExcludedWindows} hidden
 * while it runs, and the audio session of the sound, whose timestamps it aligns on the frames' clock.
 *
 * @param <P> the kind of picture
 * @param <F> the kind of frame
 */
final class ScreenCapture<P extends Picture, F> {
    /**
     * The longest wait for the capture thread to open the source.
     */
    private static final Duration OPEN_TIMEOUT = Duration.ofSeconds(15);

    /**
     * The longest wait for the capture thread to stop in {@link #close()}.
     */
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

    /**
     * The highest frame rate a capture paces itself at; higher requests are served at this rate.
     */
    private static final int MAX_RATE = 1_000;

    /**
     * Converts the source's image into a picture.
     *
     * @param <P> the kind of picture
     */
    @FunctionalInterface
    interface Grab<P> {
        /**
         * Asks a grabber for the source's image.
         *
         * @param grabber the grabber that reads the source
         * @param picture the picture receiving the image
         * @return the outcome
         */
        ScreenGrabber.Result grab(ScreenGrabber grabber, P picture);
    }

    /**
     * Creates the exchange of the pictures.
     *
     * @param <P> the kind of picture
     * @param <F> the kind of frame
     */
    @FunctionalInterface
    interface Exchanges<P extends Picture, F> {
        /**
         * Creates an exchange.
         *
         * @param width the width of the pictures
         * @param height the height of the pictures
         * @return the exchange
         */
        PictureExchange<P, F> create(int width, int height);
    }

    /**
     * The capture thread's state.
     */
    private final Worker<P, F> worker;

    /**
     * The capture thread.
     */
    private final PumpThread pump;

    /**
     * The windows hidden while the capture runs.
     */
    private final ExcludedWindows excluded;

    /**
     * Whether {@link #close()} was called.
     */
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * The audio session of the sound, or {@code null}.
     */
    private volatile AudioCaptureSession audio;

    private ScreenCapture(Worker<P, F> worker, PumpThread pump, ExcludedWindows excluded) {
        this.worker = worker;
        this.pump = pump;
        this.excluded = excluded;
    }

    /**
     * Starts the capture thread, waits for it to open the source and opens the sound when the options ask
     * for it.
     *
     * @param device the source
     * @param window the handle of a captured window, or {@link MemorySegment#NULL} for a monitor
     * @param options the capture options
     * @param primary opens the preferred grabber, or {@code null} to use the fallback only
     * @param fallback opens the fallback grabber, or {@code null} when there is none
     * @param grab converts the source's image into a picture
     * @param exchanges creates the exchange of the pictures
     * @return the open capture
     * @throws MediaException.Io if the source or its sound cannot be captured
     * @throws MediaException.Unsupported if the captured area is smaller than 2x2 pixels, or the options
     * leave out windows or ask for sound the system cannot honor
     */
    static <P extends Picture, F> ScreenCapture<P, F> start(CaptureDevice device, MemorySegment window,
                                                            ScreenCaptureOptions options,
                                                            Supplier<ScreenGrabber> primary,
                                                            Supplier<ScreenGrabber> fallback, Grab<P> grab,
                                                            Exchanges<P, F> exchanges) {
        var what = (device instanceof CaptureDevice.Window ? "the window " : "the screen ") + device.name();
        if (options.capturesAudio() && !Wasapi.available()) {
            throw new MediaException.Unsupported.Feature("screen sound", "WASAPI is not available on this system");
        }
        var excluded = device instanceof CaptureDevice.Screen
                ? ExcludedWindows.hide(options.excludedWindows())
                : ExcludedWindows.NONE;
        ScreenCapture<P, F> capture;
        try {
            var pump = new PumpThread("smalt-screen-capture", Thread.NORM_PRIORITY);
            var worker = new Worker<>(what, options, primary, fallback, grab, exchanges, pump);
            pump.start(worker);
            pump.awaitOpen(OPEN_TIMEOUT, what, worker::abandon);
            capture = new ScreenCapture<>(worker, pump, excluded);
        } catch (RuntimeException failure) {
            excluded.restore();
            throw failure;
        }
        if (options.capturesAudio()) {
            try {
                capture.audio = openAudio(window, options, capture.worker.origin);
            } catch (RuntimeException failure) {
                capture.close();
                throw failure;
            }
        }
        return capture;
    }

    /**
     * Opens the sound of a capture.
     *
     * @param window the handle of a captured window, or {@link MemorySegment#NULL} for a monitor
     * @param options the capture options
     * @param origin the {@link System#nanoTime()} reading at which the frames' timestamp zero falls
     * @return the audio session, on the clock of the frames
     */
    private static AudioCaptureSession openAudio(MemorySegment window, ScreenCaptureOptions options, long origin) {
        if (!window.equals(MemorySegment.NULL)) {
            var process = TopWindows.processId(window);
            if (process == 0) {
                throw new MediaException.Io("the window no longer exists", new IOException("GetWindowThreadProcessId failed"));
            }
            return ScreenAudio.align(WasapiStream.openProcessLoopback(process, true, options.audioOptions()), origin);
        }
        if (options.excludesCurrentProcessAudio()) {
            return ScreenAudio.align(WasapiStream.openProcessLoopback(ProcessHandle.current().pid(), false,
                    options.audioOptions()), origin);
        }
        return ScreenAudio.defaultLoopback(options, origin);
    }

    /**
     * {@return the width of the pictures}
     */
    int width() {
        return worker.exchange.width();
    }

    /**
     * {@return the height of the pictures}
     */
    int height() {
        return worker.exchange.height();
    }

    /**
     * Takes the next frame; see {@link PictureExchange#take()}.
     *
     * @return the frame, or {@code null} at the end
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    F take() throws InterruptedException {
        return worker.exchange.take();
    }

    /**
     * {@return the audio session of the sound, or empty}
     */
    Optional<AudioCaptureSession> audio() {
        return Optional.ofNullable(audio);
    }

    /**
     * {@return the grabber in use}
     */
    ScreenGrabber grabber() {
        return worker.grabber;
    }

    /**
     * Stops the capture and its sound, and shows the hidden windows again; idempotent.
     */
    void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            var sound = audio;
            if (sound != null) {
                sound.close();
            }
        } finally {
            worker.exchange.close();
            pump.join(CLOSE_TIMEOUT);
            excluded.restore();
        }
    }

    /**
     * Runs the capture on the capture thread and holds its state.
     *
     * @param <P> the kind of picture
     * @param <F> the kind of frame
     */
    private static final class Worker<P extends Picture, F> implements Runnable {
        /**
         * The source, named in failures.
         */
        private final String what;

        /**
         * The frames per second, at most {@link #MAX_RATE}.
         */
        private final Rational rate;

        /**
         * The tick period in nanoseconds, rounded down.
         */
        private final long periodNanos;

        /**
         * The region, frame rate, output size and pointer settings.
         */
        private final ScreenCaptureOptions options;

        /**
         * Opens the preferred grabber, or {@code null}.
         */
        private final Supplier<ScreenGrabber> primary;

        /**
         * Opens the fallback grabber, or {@code null}.
         */
        private final Supplier<ScreenGrabber> fallback;

        /**
         * Converts the source's image into a picture.
         */
        private final Grab<P> grab;

        /**
         * Creates the exchange.
         */
        private final Exchanges<P, F> exchanges;

        /**
         * The capture thread, told when the source is open.
         */
        private final PumpThread pump;

        /**
         * The captured area, set when the source is open.
         */
        private CaptureArea area;

        /**
         * The {@link System#nanoTime()} at which timestamp zero falls, set before the pump is told the
         * source is open.
         */
        private volatile long origin;

        /**
         * The exchange of the pictures, set before the pump is told the source is open.
         */
        private volatile PictureExchange<P, F> exchange;

        /**
         * The grabber in use; replaced by the capture thread when it falls back.
         */
        private volatile ScreenGrabber grabber;

        /**
         * Whether the opener gave up waiting.
         */
        private volatile boolean abandoned;

        Worker(String what, ScreenCaptureOptions options, Supplier<ScreenGrabber> primary,
               Supplier<ScreenGrabber> fallback, Grab<P> grab, Exchanges<P, F> exchanges, PumpThread pump) {
            this.what = what;
            this.options = options;
            this.rate = FramePacing.atMost(options.frameRate(), MAX_RATE);
            this.periodNanos = FramePacing.periodNanos(rate);
            this.primary = primary;
            this.fallback = fallback;
            this.grab = grab;
            this.exchanges = exchanges;
            this.pump = pump;
        }

        /**
         * Makes the capture thread stop as soon as it is open.
         */
        private void abandon() {
            abandoned = true;
            var pending = exchange;
            if (pending != null) {
                pending.close();
            }
        }

        @Override
        public void run() {
            var initialized = false;
            try {
                try {
                    initialized = Com.available() && Com.initialize();
                } catch (MediaException exception) {
                    // without an apartment only Windows Graphics Capture fails, and its fallback takes over
                }
                runInApartment();
            } finally {
                if (initialized) {
                    Com.uninitialize();
                }
            }
        }

        /**
         * Opens the source and captures it; runs on the capture thread in the multithreaded apartment.
         */
        private void runInApartment() {
            long start;
            try {
                Gdi.usePhysicalPixels();
                grabber = openGrabber();
                if ((grabber.width() & ~1) == 0 || (grabber.height() & ~1) == 0) {
                    throw Com.failure(what + " is " + grabber.width() + "x" + grabber.height(), 0);
                }
                area = CaptureArea.of(options, grabber.width(), grabber.height(), what);
                grabber.configure(area, options.cursor());
                var output = options.outputSize().orElse(new ScreenCaptureOptions.Size(area.width(), area.height()));
                LimitChecks.checkPicture(MediaLimits.DEFAULT, area.width(), area.height());
                LimitChecks.checkPicture(MediaLimits.DEFAULT, output.width(), output.height());
                exchange = exchanges.create(output.width(), output.height());
                start = System.nanoTime();
                origin = start;
            } catch (MediaException exception) {
                pump.failOpen(exception);
                closeGrabber();
                return;
            } catch (RuntimeException exception) {
                var message = "cannot capture " + what;
                pump.failOpen(new MediaException.Io(message, new IOException(message, exception)));
                closeGrabber();
                return;
            } finally {
                pump.markOpen();
            }
            try {
                if (!abandoned) {
                    capture(start);
                }
            } catch (MediaException exception) {
                exchange.fail(exception);
            } catch (RuntimeException exception) {
                var message = "the capture of " + what + " failed";
                exchange.fail(new MediaException.Io(message, new IOException(message, exception)));
            } finally {
                closeGrabber();
            }
        }

        /**
         * Opens the grabber of the source.
         *
         * @return the preferred grabber when it opens, otherwise the fallback
         * @throws MediaException if the fallback cannot capture the source either, or the preferred grabber
         * fails without a fallback
         */
        private ScreenGrabber openGrabber() {
            if (primary != null) {
                try {
                    return primary.get();
                } catch (MediaException exception) {
                    if (fallback == null) {
                        throw exception;
                    }
                    // The preferred API is unavailable for this source: the fallback captures it instead
                }
            }
            return fallback.get();
        }

        /**
         * Captures at the requested rate until the session closes or the source disappears.
         *
         * @param start the {@link System#nanoTime()} of the first tick
         */
        private void capture(long start) {
            var tick = 0L;
            while (exchange.sleepUntil(tickTime(start, tick))) {
                var picture = exchange.acquire();
                var timestamp = (System.nanoTime() - start) / 1_000;
                var result = grab.grab(grabber, picture);
                if (result == ScreenGrabber.Result.FALLBACK) {
                    if (fallback == null) {
                        throw new MediaException.Unsupported.Feature("screen capture", "the system stopped duplicating "
                                + what + " in a format this capture reads");
                    }
                    grabber.close();
                    grabber = fallback.get();
                    grabber.configure(area, options.cursor());
                    result = grab.grab(grabber, picture);
                }
                switch (result) {
                    case CHANGED -> exchange.publish(picture, timestamp);
                    case ENDED -> {
                        exchange.finish();
                        return;
                    }
                    default -> {
                        if (!exchange.republish(timestamp)) {
                            exchange.publish(picture, timestamp);
                        }
                    }
                }
                tick++;
                var now = System.nanoTime();
                if (now - tickTime(start, tick) > periodNanos) {
                    tick = FramePacing.ticksElapsed(rate, now - start) + 1;
                }
            }
        }

        /**
         * Returns the time of a tick of the schedule.
         *
         * @param start the time of the first tick
         * @param tick the tick's index
         * @return the tick's time on the {@link System#nanoTime()} clock
         */
        private long tickTime(long start, long tick) {
            return start + FramePacing.tickNanos(rate, tick);
        }

        /**
         * Closes the grabber, if any.
         */
        private void closeGrabber() {
            var current = grabber;
            if (current != null) {
                current.close();
            }
        }
    }
}

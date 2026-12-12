package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.CaptureDevice;
import com.github.auties00.smalt.capture.FixtureWindow;
import com.github.auties00.smalt.capture.HdrCaptureSession;
import com.github.auties00.smalt.capture.ScreenCaptureOptions;
import com.github.auties00.smalt.capture.VideoCaptureSession;
import com.github.auties00.smalt.capture.VideoDevices;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.internal.Native;
import com.github.auties00.smalt.capture.internal.convert.PqEncoder;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.image.ChromaFormat;
import com.github.auties00.smalt.image.RgbaPicture;
import com.github.auties00.smalt.image.Yuv16Picture;
import com.github.auties00.smalt.image.ops.ImageOps;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Captures the screens, windows and sound of this machine with the options of screen captures: output
 * scaling, high dynamic range, left-out windows and sound. The pictures are checked against fixture windows of
 * known colors; the sound against a quiet tone (-54 dBFS) this process plays on the default output, measured
 * at its frequency so that what other applications play does not matter.
 */
@Timeout(120)
@EnabledOnOs(value = OS.WINDOWS, disabledReason = "[platform:windows] the Windows backend runs only on Windows")
@DisplayName("Windows screen capture options on this machine")
class WindowsScreenOptionsLiveTest {
    /**
     * The frequency of the tone, away from the harmonics of mains hum and common test tones.
     */
    private static final double TONE_HZ = 997;

    /**
     * The amplitude of the tone.
     */
    private static final double TONE_AMPLITUDE = 0.002;

    private static CaptureDevice.Screen primary() throws CaptureException {
        var screen = VideoDevices.primaryScreen();
        Skip.unlessDevice(screen.isPresent(), "screen", "no screen");
        return screen.orElseThrow();
    }

    private static int pixel(RgbaPicture picture, int x, int y) {
        var offset = y * picture.stride() + 4 * x;
        return (picture.pixels()[offset] & 0xFF) << 16 | (picture.pixels()[offset + 1] & 0xFF) << 8
               | picture.pixels()[offset + 2] & 0xFF;
    }

    private static boolean near(int actual, int wanted) {
        for (var shift = 0; shift <= 16; shift += 8) {
            if (Math.abs((actual >> shift & 0xFF) - (wanted >> shift & 0xFF)) > 48) {
                return false;
            }
        }
        return true;
    }

    /**
     * Reads frames until the center pixel of the picture is near a color, or, with {@code near} false, far from
     * it, and fails with the last one seen otherwise.
     */
    private static void awaitCenter(VideoCaptureSession session, int color, boolean near)
            throws MediaException.Unsupported, MediaException.CapacityExceeded, CaptureException, InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        var last = -1;
        while (System.nanoTime() < deadline) {
            var frame = session.read();
            assertNotNull(frame);
            var rgba = ImageOps.toRgba(frame.picture());
            last = pixel(rgba, rgba.width() / 2, rgba.height() / 2);
            if (near(last, color) == near) {
                return;
            }
        }
        throw new AssertionError(String.format("the center is %06x, %s %06x", last, near ? "not" : "still", color));
    }

    @Test
    @DisplayName("a screen scaled to an output size delivers pictures of that size")
    void scaledScreen() throws CaptureException, InterruptedException {
        var screen = primary();
        var options = ScreenCaptureOptions.builder().frameRate(10).outputSize(320, 180).build();
        try (var session = (ScreenSession) VideoDevices.openCapture(screen, options)) {
            assertEquals(320, session.width());
            assertEquals(180, session.height());
            var frame = session.read();
            assertNotNull(frame);
            assertEquals(320, frame.picture().width());
            assertEquals(180, frame.picture().height());
        }
        try (var session = ScreenSession.open(screen, options, true)) {
            var frame = session.read();
            assertNotNull(frame);
            assertEquals(320, frame.picture().width(), "GDI scales too");
        }
    }

    @Test
    @DisplayName("a window scaled to half its size keeps its two halves")
    void scaledWindow() {
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(90), () -> {
            try (var fixture = FixtureWindow.split(160, 120, 320, 240)) {
                var window = fixture.find(Duration.ofSeconds(15));
                var options = ScreenCaptureOptions.builder().frameRate(15).outputSize(160, 120).build();
                for (var print : new boolean[]{false, true}) {
                    try (var session = ScreenSession.open(window, options, print)) {
                        assertEquals(160, session.width());
                        assertEquals(120, session.height());
                        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        var halves = false;
                        while (!halves && System.nanoTime() < deadline) {
                            var frame = session.read();
                            assertNotNull(frame);
                            var rgba = ImageOps.toRgba(frame.picture());
                            halves = near(pixel(rgba, 40, 60), FixtureWindow.RED) && near(pixel(rgba, 120, 60), FixtureWindow.BLUE);
                        }
                        assertTrue(halves, "the scaled window shows red then blue (PrintWindow " + print + ")");
                    }
                }
            }
        });
    }

    @Test
    @DisplayName("an HDR capture delivers 10-bit BT.2100 PQ pictures whose SDR green is the display's SDR white")
    void hdr() {
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(90), () -> {
            var screen = primary();
            try (var fixture = FixtureWindow.solidOnTop(FixtureWindow.GREEN, screen.x() + 200, screen.y() + 200, 200, 160)) {
                var options = ScreenCaptureOptions.builder().frameRate(15).region(240, 240, 120, 80).build();
                try (var session = (HdrScreenSession) VideoDevices.openHdrCapture(screen, options)) {
                    assertTrue(session.duplicating(), "desktop duplication in floating point");
                    assertEquals(120, session.width());
                    assertEquals(80, session.height());
                    // the fixture's green is SDR content, which the system shows at its SDR white level
                    var white = Displays.sdrWhite(screen.id());
                    var expected = Yuv16Picture.allocate(2, 2, ChromaFormat.YUV420, 10, false, HdrCaptureSession.COLOR);
                    var green = new float[]{0, white, 0, 0, white, 0};
                    new PqEncoder().encode(green, green, 0, 2, expected, 0);
                    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    String last = "no frame";
                    while (System.nanoTime() < deadline) {
                        var frame = session.read();
                        assertNotNull(frame);
                        var picture = frame.picture();
                        assertEquals(10, picture.bitDepth());
                        assertEquals(HdrCaptureSession.COLOR, picture.color());
                        var luma = picture.y()[40 * picture.yStride() + 60];
                        var cb = picture.u()[20 * picture.uvStride() + 30];
                        var cr = picture.v()[20 * picture.uvStride() + 30];
                        if (Math.abs(luma - expected.y()[0]) <= 1 && Math.abs(cb - expected.u()[0]) <= 1
                            && Math.abs(cr - expected.v()[0]) <= 1) {
                            return;
                        }
                        last = "Y'CbCr " + luma + "/" + cb + "/" + cr + " instead of " + expected.y()[0] + "/"
                               + expected.u()[0] + "/" + expected.v()[0] + " at SDR white " + white;
                    }
                    throw new AssertionError(last);
                }
            }
        });
    }

    @Test
    @DisplayName("an HDR capture falls back to GDI, whose 8-bit copy is encoded the same way")
    void hdrThroughGdi() throws CaptureException, InterruptedException {
        var screen = primary();
        try (var session = HdrScreenSession.open(screen, ScreenCaptureOptions.builder().frameRate(10).outputSize(64, 36).build(), true)) {
            assertTrue(!session.duplicating());
            var frame = session.read();
            assertNotNull(frame);
            assertEquals(64, frame.picture().width());
            for (var sample : frame.picture().y()) {
                assertTrue(sample >= 64 && sample <= 940, "luma " + sample + " in the narrow range");
            }
        }
    }

    @Test
    @DisplayName("a screen capture leaves out a window of this process, showing what lies under it")
    void excludedOwnWindow() {
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(90), () -> {
            var screen = primary();
            var x = 220;
            var y = 220;
            try (var fixture = FixtureWindow.solidOnTop(FixtureWindow.GREEN, screen.x() + x, screen.y() + y, 200, 160);
                 var own = OwnWindow.show(screen.x() + x, screen.y() + y, 200, 160)) {
                var region = ScreenCaptureOptions.builder().frameRate(15).region(x + 60, y + 40, 80, 80);
                try (var session = VideoDevices.openCapture(screen, region.build())) {
                    // the own window, filled with the window frame color, covers the green fixture
                    awaitCenter(session, FixtureWindow.GREEN, false);
                }
                var window = new CaptureDevice.Window(Long.toUnsignedString(own.handle().address()), "own", "java",
                        screen.x() + x, screen.y() + y, 200, 160);
                try (var session = VideoDevices.openCapture(screen, region.excludedWindows(List.of(window)).build())) {
                    assertEquals(ExcludedWindows.WDA_EXCLUDEFROMCAPTURE, TopWindows.displayAffinity(own.handle()));
                    awaitCenter(session, FixtureWindow.GREEN, true);
                }
                assertEquals(0, TopWindows.displayAffinity(own.handle()), "the affinity is restored at close");
                var other = fixture.find(Duration.ofSeconds(15));
                assertThrows(CaptureException.Unsupported.class, () -> VideoDevices.openCapture(screen,
                        ScreenCaptureOptions.builder().excludedWindows(List.of(other)).build()));
            }
        });
    }

    @Test
    @DisplayName("the sound of a screen holds this process's tone, unless the current process is left out")
    void screenSound() throws CaptureException, InterruptedException {
        var screen = primary();
        var output = AudioDevices.defaultOutput();
        Skip.unlessDevice(output.isPresent(), "audio-output", "no default output");
        var failure = new AtomicReference<Throwable>();
        try (var player = AudioDevices.openPlayback(output.orElseThrow(), AudioStreamOptions.defaults())) {
            var writer = play(player, failure);
            try {
                var options = ScreenCaptureOptions.builder().frameRate(10).capturesAudio(true)
                        .audioOptions(AudioStreamOptions.builder().sampleRate(48_000).channels(1)
                                .bufferDuration(Duration.ofSeconds(2)).build());
                try (var session = VideoDevices.openCapture(screen, options.build())) {
                    var audio = session.audio().orElseThrow();
                    assertEquals(48_000, audio.sampleRate());
                    assertEquals(1, audio.channels());
                    var frame = session.read();
                    assertNotNull(frame);
                    var amplitude = toneAmplitude(audio, 48_000);
                    System.out.println("tone in the screen sound: " + amplitude + " (" + TONE_AMPLITUDE + " played)");
                    assertTrue(amplitude > TONE_AMPLITUDE / 2, "the tone is captured: " + amplitude);
                    var later = session.read();
                    assertNotNull(later);
                    assertTrue(Math.abs(audio.timestampMicros() - later.timestampMicros()) < 1_000_000,
                            "sound at " + audio.timestampMicros() + " and frames at " + later.timestampMicros()
                            + " share a clock");
                }
                try (var session = VideoDevices.openCapture(screen, options.excludesCurrentProcessAudio(true).build())) {
                    var audio = session.audio().orElseThrow();
                    assertTrue(audio.device().id().startsWith("process-loopback:exclude:"), audio.device().id());
                    var amplitude = toneAmplitude(audio, 48_000);
                    System.out.println("tone in the screen sound without this process: " + amplitude);
                    // half the tone: what is left is not this process's stream, but may be the same sound played again
                    // by another process (an audio enhancement service, "Listen to this device"), as on the machine
                    // that wrote this test, where 1/8 of the tone came back that way
                    assertTrue(amplitude < TONE_AMPLITUDE / 2, "the tone of this process is left out: " + amplitude);
                }
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
        assertEquals(null, failure.get());
    }

    @Test
    @DisplayName("the process loopback of this process holds its tone, and a window records its process tree")
    void processSound() throws CaptureException, InterruptedException {
        var output = AudioDevices.defaultOutput();
        Skip.unlessDevice(output.isPresent(), "audio-output", "no default output");
        var failure = new AtomicReference<Throwable>();
        var options = AudioStreamOptions.builder().sampleRate(48_000).channels(1).bufferDuration(Duration.ofSeconds(2)).build();
        try (var player = AudioDevices.openPlayback(output.orElseThrow(), AudioStreamOptions.defaults())) {
            var writer = play(player, failure);
            try (var own = WasapiStream.openProcessLoopback(ProcessHandle.current().pid(), true, options)) {
                var amplitude = toneAmplitude(own, 48_000);
                System.out.println("tone in the loopback of this process: " + amplitude);
                assertTrue(amplitude > TONE_AMPLITUDE / 2, "the tone of this process is captured: " + amplitude);
            } finally {
                writer.interrupt();
                player.close();
                writer.join(2_000);
            }
        }
        assertEquals(null, failure.get());
        try (var fixture = FixtureWindow.split(160, 120, 320, 240)) {
            var window = fixture.find(Duration.ofSeconds(15));
            try (var session = VideoDevices.openCapture(window, ScreenCaptureOptions.builder().capturesAudio(true).build())) {
                var audio = session.audio().orElseThrow();
                var pid = TopWindows.processId(TopWindows.handle(window.id()));
                assertEquals("process-loopback:include:" + pid, audio.device().id());
                assertNotNull(session.read());
            }
        }
    }

    /** Plays the tone on its own thread until interrupted. */
    private static Thread play(AudioPlaybackSession session, AtomicReference<Throwable> failure) {
        return Thread.ofPlatform().daemon().start(() -> {
            var position = 0L;
            var frames = session.periodFrames();
            var channels = session.channels();
            var samples = new float[frames * channels];
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    for (var i = 0; i < frames; i++) {
                        var value = (float) (TONE_AMPLITUDE * Math.sin(2 * Math.PI * TONE_HZ * (position + i) / session.sampleRate()));
                        for (var c = 0; c < channels; c++) {
                            samples[i * channels + c] = value;
                        }
                    }
                    if (session.write(samples, 0, frames) < frames) {
                        return;
                    }
                    position += frames;
                }
            } catch (InterruptedException exception) {
                // stopped
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });
    }

    /**
     * Reads half a second of mono sound after a quarter second of settling and returns the amplitude of the
     * tone's frequency in it (Goertzel); a capture that delivers nothing within three seconds, as a loopback
     * of silence does, has none.
     */
    private static double toneAmplitude(AudioCaptureSession audio, int rate) throws CaptureException, InterruptedException {
        var captured = new float[rate / 2];
        var settle = new float[rate / 4];
        var count = new AtomicReference<Integer>(0);
        var failure = new AtomicReference<Exception>();
        var reader = Thread.ofPlatform().daemon().start(() -> {
            try {
                audio.read(settle, 0, settle.length);
                var read = 0;
                while (read < captured.length) {
                    var n = audio.read(captured, read, captured.length - read);
                    if (n <= 0) {
                        break;
                    }
                    read += n;
                }
                count.set(read);
            } catch (InterruptedException exception) {
                // stopped
            } catch (RuntimeException | CaptureException exception) {
                failure.set(exception);
            }
        });
        reader.join(Duration.ofSeconds(3));
        if (reader.isAlive()) {
            audio.close();
            reader.join(Duration.ofSeconds(2));
        }
        switch (failure.get()) {
            case null -> { }
            case CaptureException exception -> throw exception;
            case RuntimeException exception -> throw exception;
            default -> throw new AssertionError(failure.get());
        }
        var frames = count.get();
        if (frames < captured.length) {
            return 0;
        }
        var coefficient = 2 * Math.cos(2 * Math.PI * TONE_HZ / rate);
        double s1 = 0;
        double s2 = 0;
        for (var sample : captured) {
            var s0 = sample + coefficient * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        var power = s1 * s1 + s2 * s2 - coefficient * s1 * s2;
        return 2 * Math.sqrt(Math.max(0, power)) / captured.length;
    }

    /**
     * A top-most popup window of this process, shown by a thread that pumps its messages.
     *
     * @param handle the window
     * @param thread the thread that owns it
     * @param running cleared to stop the thread
     */
    private record OwnWindow(MemorySegment handle, Thread thread, java.util.concurrent.atomic.AtomicBoolean running)
            implements AutoCloseable {
        private static final int WS_POPUP = 0x80000000;

        private static final int WS_VISIBLE = 0x10000000;

        private static final int SS_BLACKRECT = 0x4;

        private static final int WS_EX_TOPMOST = 0x8;

        private static final int WS_EX_TOOLWINDOW = 0x80;

        private static final int WS_EX_NOACTIVATE = 0x08000000;

        private static final int PM_REMOVE = 1;

        static OwnWindow show(int x, int y, int width, int height) throws InterruptedException {
            var user = Native.library("user32").orElseThrow();
            MethodHandle create = Native.function(user, "CreateWindowExW", FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS,
                    ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
            MethodHandle peek = Native.function(user, "PeekMessageW", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS,
                    JAVA_INT, JAVA_INT, JAVA_INT));
            MethodHandle translate = Native.function(user, "TranslateMessage", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            MethodHandle dispatch = Native.function(user, "DispatchMessageW", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
            MethodHandle destroy = Native.function(user, "DestroyWindow", FunctionDescriptor.of(JAVA_INT, ADDRESS));
            var created = new AtomicReference<MemorySegment>();
            var ready = new CountDownLatch(1);
            var running = new java.util.concurrent.atomic.AtomicBoolean(true);
            var thread = Thread.ofPlatform().daemon().name("own-window").start(() -> {
                try (var arena = Arena.ofConfined()) {
                    Gdi.usePhysicalPixels();
                    var className = arena.allocateFrom("STATIC\0", StandardCharsets.UTF_16LE);
                    var title = arena.allocateFrom("smalt-own-window\0", StandardCharsets.UTF_16LE);
                    var window = (MemorySegment) create.invokeExact(WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE,
                            className, title, WS_POPUP | WS_VISIBLE | SS_BLACKRECT, x, y, width, height, MemorySegment.NULL,
                            MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL);
                    created.set(window);
                    ready.countDown();
                    var message = arena.allocate(48, 8);
                    while (running.get()) {
                        while ((int) peek.invokeExact(message, MemorySegment.NULL, 0, 0, PM_REMOVE) != 0) {
                            var translated = (int) translate.invokeExact(message);
                            var dispatched = (long) dispatch.invokeExact(message);
                        }
                        Thread.sleep(10);
                    }
                    if (!window.equals(MemorySegment.NULL)) {
                        var destroyed = (int) destroy.invokeExact(window);
                    }
                } catch (Throwable throwable) {
                    ready.countDown();
                }
            });
            ready.await();
            var window = created.get();
            if (window == null || window.equals(MemorySegment.NULL)) {
                running.set(false);
                throw Skip.now("device:window", "cannot show a window of this process");
            }
            Thread.sleep(300);
            return new OwnWindow(window, thread, running);
        }

        @Override
        public void close() throws InterruptedException {
            running.set(false);
            thread.join(2_000);
        }
    }
}

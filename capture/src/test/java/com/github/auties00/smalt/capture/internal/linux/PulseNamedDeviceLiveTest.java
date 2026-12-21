package com.github.auties00.smalt.capture.internal.linux;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opens sessions of a null sink and its monitor that {@code pactl} then removes, or tries to move to another sink, which
 * is the default and plays noise: none may go on there. CI runs it against PulseAudio and, with {@code PULSE_SERVER},
 * against PipeWire's {@code pipewire-pulse}.
 */
@DisplayName("sessions of a named sound-server device never continue on another (live)")
@EnabledOnOs(value = OS.LINUX, disabledReason = "[platform:linux] the Linux backend runs only on Linux")
class PulseNamedDeviceLiveTest {
    private static final String NAMED = "smalt_named";
    private static final String OTHER = "smalt_other";
    private static final Duration LIMIT = Duration.ofSeconds(60);
    private static final Pattern STREAM = Pattern.compile("^(?:Sink Input|Source Output) #(\\d+)");
    private static final Pattern DEVICE = Pattern.compile("(?m)^\\s*(?:Sink|Source): (\\d+)$");

    private enum Kind {
        MICROPHONE, VOICE, LOOPBACK, PLAYBACK;

        private AudioDevice device() throws CaptureException {
            return this == MICROPHONE || this == VOICE ? AudioDevices.input(PulseDevices.PREFIX + NAMED + ".monitor").orElseThrow()
                    : AudioDevices.output(PulseDevices.PREFIX + NAMED).orElseThrow();
        }

        private AutoCloseable open(AudioDevice device) throws CaptureException, InterruptedException {
            var options = AudioStreamOptions.forVoice();
            return switch (this) {
                case MICROPHONE -> AudioDevices.openCapture((AudioDevice.Input) device, options);
                case VOICE -> AudioDevices.openCapture((AudioDevice.Input) device, options.toBuilder().voiceProcessing(true).build());
                case LOOPBACK -> AudioDevices.openLoopback((AudioDevice.Output) device, options);
                case PLAYBACK -> AudioDevices.openPlayback((AudioDevice.Output) device, options);
            };
        }
    }

    private String namedModule;
    private String otherModule;
    private PulseServer.Snapshot before;

    @BeforeEach
    void addSinks() throws IOException, InterruptedException, CaptureException {
        before = PulseLiveTest.snapshot();
        namedModule = PulseLiveTest.pactl("load-module", "module-null-sink", "sink_name=" + NAMED).trim();
        otherModule = PulseLiveTest.pactl("load-module", "module-null-sink", "sink_name=" + OTHER).trim();
        awaitNamed(true);
        PulseLiveTest.pactl("set-default-sink", OTHER);
        PulseLiveTest.pactl("set-default-source", OTHER + ".monitor");
    }

    @AfterEach
    void removeSinks() throws IOException, InterruptedException {
        if (before != null && before.defaultSink() != null) {
            PulseLiveTest.pactl("set-default-sink", before.defaultSink());
        }
        if (before != null && before.defaultSource() != null) {
            PulseLiveTest.pactl("set-default-source", before.defaultSource());
        }
        if (namedModule != null) {
            PulseLiveTest.pactl("unload-module", namedModule);
        }
        if (otherModule != null) {
            PulseLiveTest.pactl("unload-module", otherModule);
        }
    }

    private void removeNamed() throws IOException, InterruptedException {
        PulseLiveTest.pactl("unload-module", namedModule);
        namedModule = null;
    }

    private static void awaitNamed(boolean present) throws InterruptedException, CaptureException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (AudioDevices.output(PulseDevices.PREFIX + NAMED).isPresent() != present
                || AudioDevices.input(PulseDevices.PREFIX + NAMED + ".monitor").isPresent() != present) {
            assertTrue(System.nanoTime() < deadline, "the server lists the sink: " + !present);
            Thread.sleep(50);
        }
    }

    /** Plays noise on the other sink, so that a session which ends up there records more than silence. */
    private static final class Noise implements AutoCloseable {
        private final AudioPlaybackSession session;
        private final Thread writer;

        private Noise() throws CaptureException, InterruptedException {
            session = AudioDevices.openPlayback(AudioDevices.output(PulseDevices.PREFIX + OTHER).orElseThrow(), AudioStreamOptions.forVoice());
            var random = new SplittableRandom(11);
            var noise = new float[session.sampleRate() * session.channels()];
            for (var index = 0; index < noise.length; index++) {
                noise[index] = (float) random.nextDouble(-0.5, 0.5);
            }
            writer = Thread.ofVirtual().start(() -> {
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        session.write(noise, 0, session.sampleRate());
                    }
                } catch (CaptureException | InterruptedException exception) {
                    // the test is over
                }
            });
        }

        @Override
        public void close() {
            writer.interrupt();
            session.close();
        }
    }

    /** Moves 100 ms of audio and returns the frames moved, or {@code -1} at the end; what is recorded must be silence. */
    private static int transfer(AutoCloseable session) throws CaptureException, InterruptedException {
        if (session instanceof AudioPlaybackSession playback) {
            var frames = playback.sampleRate() / 10;
            return playback.write(new float[frames * playback.channels()], 0, frames);
        }
        var capture = (AudioCaptureSession) session;
        var frames = capture.sampleRate() / 10;
        var samples = new float[frames * capture.channels()];
        var read = capture.read(samples, 0, frames);
        for (var index = 0; index < read * capture.channels(); index++) {
            assertTrue(Math.abs(samples[index]) < 0.05f, "another source is recorded: " + samples[index]);
        }
        return read;
    }

    private static void transfer(AutoCloseable session, int count) throws CaptureException, InterruptedException {
        for (var index = 0; index < count; index++) {
            assertTrue(transfer(session) > 0, "the session ended after " + index + " transfers");
        }
    }

    private static void assertFails(AutoCloseable session) throws CaptureException, InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        assertThrows(CaptureException.class, () -> {
            while (transfer(session) > 0) {
                assertTrue(System.nanoTime() < deadline, "the session goes on without its device");
            }
        });
        if (session instanceof AudioCaptureSession capture) {
            assertEquals(-1, capture.read(new float[capture.channels()], 0, 1));
        } else {
            transfer(session);
        }
    }

    /**
     * Lists the streams of this process as {@code pactl} does: the sink or source of each, by stream index; those of the
     * echo canceller a voice capture runs on PipeWire are left out.
     */
    private static Map<String, String> streams(Kind kind) throws IOException, InterruptedException {
        var streams = new HashMap<String, String>();
        var list = PulseLiveTest.pactl("list", kind == Kind.PLAYBACK ? "sink-inputs" : "source-outputs");
        for (var block : list.split("(?m)^(?=(?:Sink Input|Source Output) #)")) {
            var stream = STREAM.matcher(block);
            var device = DEVICE.matcher(block);
            if (stream.find() && device.find() && block.contains("application.process.id = \"" + ProcessHandle.current().pid() + "\"")
                    && !block.contains("node.name = \"" + PipeWireEchoCancel.PREFIX)) {
                streams.put(stream.group(1), device.group(1));
            }
        }
        return streams;
    }

    private static boolean move(Kind kind, String stream) throws IOException, InterruptedException {
        var process = new ProcessBuilder("pactl", kind == Kind.PLAYBACK ? "move-sink-input" : "move-source-output", stream,
                kind == Kind.PLAYBACK ? OTHER : OTHER + ".monitor").redirectErrorStream(true).start();
        System.out.print(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return process.exitValue() == 0;
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("a device removed before it is opened fails to open instead of opening the default device")
    void missing(Kind kind) throws CaptureException, IOException, InterruptedException {
        var device = kind.device();
        removeNamed();
        awaitNamed(false);
        assertTimeoutPreemptively(LIMIT, () -> assertThrows(CaptureException.class, () -> kind.open(device).close()));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("a device removed while a session runs ends it with one failure, without a sound of the default device")
    void removed(Kind kind) {
        assertTimeoutPreemptively(LIMIT, () -> {
            try (var _ = new Noise(); var session = kind.open(kind.device())) {
                transfer(session, 5);
                removeNamed();
                assertFails(session);
            }
        });
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("a stream moved to another device stays where it is, or, with voice processing on PulseAudio, ends its session")
    void moved(Kind kind) {
        assertTimeoutPreemptively(LIMIT, () -> {
            try (var _ = new Noise()) {
                var others = streams(kind);
                try (var session = kind.open(kind.device())) {
                    transfer(session, 5);
                    var opened = streams(kind);
                    opened.keySet().removeAll(others.keySet());
                    assertEquals(1, opened.size(), opened.toString());
                    var stream = opened.entrySet().iterator().next();
                    if (move(kind, stream.getKey())) {
                        assertEquals(Kind.VOICE, kind, "the server moved the stream");
                        assertFails(session);
                    } else {
                        transfer(session, 5);
                        assertEquals(stream.getValue(), streams(kind).get(stream.getKey()));
                    }
                }
            }
        });
    }
}

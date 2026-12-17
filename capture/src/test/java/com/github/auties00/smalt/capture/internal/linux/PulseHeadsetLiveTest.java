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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plays on null sinks that carry the properties of a Bluetooth headset's sinks, one per profile, and replaces them as a
 * profile switch does. The default sink is that of another headset with the same description, whose monitor must stay
 * silent. CI runs it against PulseAudio and, with {@code PULSE_SERVER}, against PipeWire's {@code pipewire-pulse}.
 */
@DisplayName("a playback follows its Bluetooth headset through a profile switch (live)")
@EnabledOnOs(value = OS.LINUX, disabledReason = "[platform:linux] the Linux backend runs only on Linux")
class PulseHeadsetLiveTest {
    private static final String STEREO = "smalt_headset.stereo";
    private static final String HANDS_FREE = "smalt_headset.handsfree";
    private static final String OTHER = "smalt_other_headset";
    private static final String HEADSET_ADDRESS = "02:00:5E:10:00:01";
    private static final String OTHER_ADDRESS = "02:00:5E:10:00:02";
    private static final double FREQUENCY = 440;
    private static final Duration LIMIT = Duration.ofSeconds(90);

    private final ArrayDeque<String> modules = new ArrayDeque<>();
    private PulseServer.Snapshot before;

    @BeforeEach
    void addSinks() throws IOException, InterruptedException {
        before = PulseLiveTest.snapshot();
        load(OTHER, OTHER_ADDRESS, 48_000, 2);
        await(OTHER, true);
        PulseLiveTest.pactl("set-default-sink", OTHER);
    }

    @AfterEach
    void removeSinks() throws IOException, InterruptedException {
        if (before != null && before.defaultSink() != null) {
            PulseLiveTest.pactl("set-default-sink", before.defaultSink());
        }
        while (!modules.isEmpty()) {
            PulseLiveTest.pactl("unload-module", modules.pop());
        }
    }

    private String load(String name, String address, int rate, int channels) throws IOException, InterruptedException {
        var module = PulseLiveTest.pactl("load-module", "module-null-sink", "sink_name=" + name, "rate=" + rate, "channels=" + channels,
                "sink_properties=\"device.description=Headphones device.bus=bluetooth device.string=" + address + "\"").trim();
        modules.push(module);
        return module;
    }

    private void unload(String module) throws IOException, InterruptedException {
        PulseLiveTest.pactl("unload-module", module);
        modules.remove(module);
    }

    private static void await(String sink, boolean present) throws InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (PulseDevices.lists(PulseLiveTest.snapshot(), true, sink) != present) {
            assertTrue(System.nanoTime() < deadline, "the server lists " + sink + ": " + !present);
            Thread.sleep(50);
        }
    }

    private static AudioDevice.Output output(String sink) throws CaptureException {
        return AudioDevices.output(PulseDevices.PREFIX + sink).orElseThrow();
    }

    /** Writes a tone for as long as the session lives and keeps the failure that ends it. */
    private static final class Tone implements AutoCloseable {
        private final AudioPlaybackSession session;
        private final AtomicReference<CaptureException> failure = new AtomicReference<>();
        private final Thread writer;

        private Tone(String sink) throws CaptureException, InterruptedException {
            session = AudioDevices.openPlayback(output(sink), AudioStreamOptions.defaults());
            writer = Thread.ofPlatform().daemon().start(this::write);
        }

        private void write() {
            var frames = session.periodFrames();
            var channels = session.channels();
            var samples = new float[frames * channels];
            try {
                for (var position = 0L; ; position += frames) {
                    for (var index = 0; index < samples.length; index++) {
                        var frame = position + index / channels;
                        samples[index] = (float) (0.5 * Math.sin(2 * Math.PI * FREQUENCY * frame / session.sampleRate()));
                    }
                    if (session.write(samples, 0, frames) < frames) {
                        return;
                    }
                }
            } catch (CaptureException exception) {
                failure.set(exception);
            } catch (InterruptedException exception) {
                // the test is over
            }
        }

        @Override
        public void close() {
            session.close();
        }
    }

    private static float[] record(AudioCaptureSession monitor, int millis) throws CaptureException, InterruptedException {
        var frames = monitor.sampleRate() * millis / 1_000;
        var samples = new float[frames * monitor.channels()];
        assertEquals(frames, monitor.read(samples, 0, frames));
        var mono = new float[frames];
        for (var index = 0; index < frames; index++) {
            mono[index] = samples[index * monitor.channels()];
        }
        return mono;
    }

    /** Returns the share of the tone's frequency in the power of a signal (Goertzel), or 0 for silence. */
    private static double toneRatio(float[] mono, int rate) {
        var coefficient = 2 * Math.cos(2 * Math.PI * FREQUENCY / rate);
        double s1 = 0;
        double s2 = 0;
        double energy = 0;
        for (var sample : mono) {
            var s0 = sample + coefficient * s1 - s2;
            s2 = s1;
            s1 = s0;
            energy += sample * sample;
        }
        return energy < 1e-3 * mono.length ? 0 : 2 * (s1 * s1 + s2 * s2 - coefficient * s1 * s2) / (mono.length * energy);
    }

    /** Waits until the tone plays on a sink, read from its monitor. */
    private static void assertHeard(String sink) throws CaptureException, InterruptedException {
        try (var monitor = AudioDevices.openLoopback(output(sink), AudioStreamOptions.forVoice())) {
            var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            double ratio;
            do {
                assertTrue(System.nanoTime() < deadline, "the tone does not play on " + sink);
                ratio = toneRatio(record(monitor, 200), monitor.sampleRate());
            } while (ratio < 0.95);
            System.out.println("tone on " + sink + ": ratio " + ratio);
        }
    }

    /** Records the sink of the other headset while a test runs; nothing may ever play there. */
    private static final class Silence implements AutoCloseable {
        private final AudioCaptureSession monitor;
        private final Thread reader;
        private volatile float loudest;

        private Silence() throws CaptureException, InterruptedException {
            monitor = AudioDevices.openLoopback(output(OTHER), AudioStreamOptions.forVoice());
            reader = Thread.ofPlatform().daemon().start(() -> {
                var samples = new float[160];
                try {
                    while (monitor.read(samples, 0, 160) > 0) {
                        for (var sample : samples) {
                            loudest = Math.max(loudest, Math.abs(sample));
                        }
                    }
                } catch (CaptureException | InterruptedException exception) {
                    loudest = Float.POSITIVE_INFINITY;
                }
            });
        }

        @Override
        public void close() throws InterruptedException {
            monitor.close();
            reader.join(5_000);
            assertEquals(0, loudest, 1e-3f, "the sound of one headset played on another");
        }
    }

    private static void assertPlaying(Tone tone) {
        assertNull(tone.failure.get());
        assertTrue(tone.session.queued() <= tone.session.bufferFrames());
        var delay = tone.session.delayMicros();
        assertTrue(delay < 2_000_000, "delay " + delay + " us");
        assertEquals(PulseDevices.PREFIX + STEREO, tone.session.device().id(), "the device the session was opened on");
    }

    @Test
    @DisplayName("to the hands-free sink, which appears after the stereo one went away, and back")
    void switches() {
        assertTimeoutPreemptively(LIMIT, () -> {
            var stereo = load(STEREO, HEADSET_ADDRESS, 44_100, 2);
            await(STEREO, true);
            try (var _ = new Silence(); var tone = new Tone(STEREO)) {
                assertEquals(44_100, tone.session.sampleRate());
                assertHeard(STEREO);
                unload(stereo);
                await(STEREO, false);
                Thread.sleep(500);
                var handsFree = load(HANDS_FREE, HEADSET_ADDRESS, 16_000, 1);
                await(HANDS_FREE, true);
                assertHeard(HANDS_FREE);
                assertPlaying(tone);
                unload(handsFree);
                load(STEREO, HEADSET_ADDRESS, 44_100, 2);
                await(STEREO, true);
                assertHeard(STEREO);
                assertPlaying(tone);
            }
        });
    }

    @Test
    @DisplayName("to a new sink of another format under the same name, as PipeWire's session manager makes it")
    void sameName() {
        assertTimeoutPreemptively(LIMIT, () -> {
            var stereo = load(STEREO, HEADSET_ADDRESS, 48_000, 2);
            await(STEREO, true);
            try (var _ = new Silence(); var tone = new Tone(STEREO)) {
                assertHeard(STEREO);
                unload(stereo);
                load(STEREO, HEADSET_ADDRESS, 8_000, 1);
                await(STEREO, true);
                assertHeard(STEREO);
                assertPlaying(tone);
            }
        });
    }

    @Test
    @DisplayName("to the sink that is there already when the other goes away")
    void both() {
        assertTimeoutPreemptively(LIMIT, () -> {
            var stereo = load(STEREO, HEADSET_ADDRESS, 48_000, 2);
            load(HANDS_FREE, HEADSET_ADDRESS, 32_000, 1);
            await(STEREO, true);
            await(HANDS_FREE, true);
            try (var _ = new Silence(); var tone = new Tone(STEREO)) {
                assertHeard(STEREO);
                unload(stereo);
                assertHeard(HANDS_FREE);
                assertPlaying(tone);
            }
        });
    }

    @Test
    @DisplayName("a headset that does not come back ends the session, though another of the same name plays by default")
    void gone() {
        assertTimeoutPreemptively(LIMIT, () -> {
            var stereo = load(STEREO, HEADSET_ADDRESS, 48_000, 2);
            await(STEREO, true);
            try (var _ = new Silence(); var tone = new Tone(STEREO)) {
                assertHeard(STEREO);
                var start = System.nanoTime();
                unload(stereo);
                tone.writer.join(20_000);
                var waited = Duration.ofNanos(System.nanoTime() - start);
                System.out.println("the session ended after " + waited);
                assertInstanceOf(CaptureException.class, tone.failure.get());
                assertTrue(waited.toSeconds() >= 4, "the session waits for the headset: " + waited);
                assertEquals(0, tone.session.write(new float[10 * tone.session.channels()], 0, 10), "a later write");
            }
        });
    }
}

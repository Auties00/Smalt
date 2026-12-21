package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDeviceListener;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioSampleFormat;
import com.github.auties00.smalt.capture.audio.AudioShareMode;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.lang.foreign.Arena;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lists and streams the audio endpoints of the machine running the tests through WASAPI. Tests
 * that need a microphone or an output skip when there is none. Tests that play a tone use only a
 * VB-Audio Virtual Cable ("CABLE Input" render endpoint, named "Speakers (VB-Audio Virtual Cable)" on some Windows
 * versions, and "CABLE Output" capture endpoint) and skip
 * without one, so nothing is ever heard; the default output only ever receives silence. Measured
 * latencies are printed to the test output.
 */
@EnabledOnOs(value = OS.WINDOWS, disabledReason = "[platform:windows] WASAPI runs only on Windows")
@Timeout(60)
@DisplayName("WASAPI audio devices on this machine")
class WasapiAudioTest {
    private static Optional<AudioDevice.Output> cableInput() throws CaptureException {
        return AudioDevices.outputs().stream().filter(device -> device.name().startsWith("CABLE Input")
                || device.name().contains("(VB-Audio Virtual Cable)")).findFirst();
    }

    private static Optional<AudioDevice.Output> cableOrDefaultOutput() throws CaptureException {
        var cable = cableInput();
        return cable.isPresent() ? cable : AudioDevices.defaultOutput();
    }

    private static Optional<AudioDevice.Input> cableOutput() throws CaptureException {
        return AudioDevices.inputs().stream().filter(device -> device.name().startsWith("CABLE Output")
                || device.name().contains("(VB-Audio Virtual Cable)")).findFirst();
    }

    private static boolean recording(AudioDevice.Input device) throws CaptureException {
        return Apartment.call("smalt-test-recording", () -> {
            try (var arena = Arena.ofConfined()) {
                var endpoint = WasapiDevices.open(device.id(), device.name(), arena);
                try {
                    return WasapiHeadset.inUse(endpoint, arena);
                } finally {
                    Com.release(endpoint);
                }
            }
        });
    }

    private static float[] tone(int frames, int rate, int channels, double frequency, double amplitude, long startFrame) {
        var samples = new float[frames * channels];
        for (var i = 0; i < frames; i++) {
            var value = (float) (amplitude * Math.sin(2 * Math.PI * frequency * (startFrame + i) / rate));
            for (var c = 0; c < channels; c++) {
                samples[i * channels + c] = value;
            }
        }
        return samples;
    }

    /** Returns the power of one frequency relative to the total power of a mono signal (Goertzel). */
    private static double toneRatio(float[] mono, int length, int rate, double frequency) {
        var coefficient = 2 * Math.cos(2 * Math.PI * frequency / rate);
        double s1 = 0;
        double s2 = 0;
        double energy = 0;
        for (var i = 0; i < length; i++) {
            var s0 = mono[i] + coefficient * s1 - s2;
            s2 = s1;
            s1 = s0;
            energy += mono[i] * mono[i];
        }
        var power = s1 * s1 + s2 * s2 - coefficient * s1 * s2;
        return energy == 0 ? 0 : 2 * power / (length * energy);
    }

    private static List<String> audioThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .map(Thread::getName)
                .filter(name -> name.startsWith("smalt-audio-"))
                .toList();
    }

    /** Plays a tone on a session from a background thread until stopped. */
    private static Thread playTone(AudioPlaybackSession session, double frequency, AtomicReference<Throwable> failure) {
        return Thread.ofPlatform().daemon().start(() -> {
            var position = 0L;
            var frames = session.periodFrames();
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    var samples = tone(frames, session.sampleRate(), session.channels(), frequency, 0.5, position);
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

    @Nested
    @DisplayName("enumeration")
    class Enumeration {
        @Test
        @DisplayName("lists active endpoints with unique ids, the default first, with their mix format first")
        void list() throws CaptureException {
            var start = System.nanoTime();
            var inputs = AudioDevices.inputs();
            var outputs = AudioDevices.outputs();
            var elapsed = Duration.ofNanos(System.nanoTime() - start);
            System.out.println("enumerated " + inputs.size() + " inputs and " + outputs.size() + " outputs in " + elapsed.toMillis() + " ms");
            inputs.forEach(device -> System.out.println("  input  " + device));
            outputs.forEach(device -> System.out.println("  output " + device));
            var ids = new HashSet<String>();
            for (var device : List.<AudioDevice>copyOf(concat(inputs, outputs))) {
                assertTrue(ids.add(device.id()), "duplicate id " + device.id());
                assertFalse(device.name().isBlank());
                assertTrue(device.id().startsWith("{0.0."), device.id());
                assertFalse(device.formats().isEmpty(), "no mix format for " + device.name());
            }
            if (!inputs.isEmpty() && inputs.stream().anyMatch(AudioDevice::defaultDevice)) {
                assertTrue(inputs.getFirst().defaultDevice());
                assertEquals(1, inputs.stream().filter(AudioDevice::defaultDevice).count());
            }
            if (!outputs.isEmpty() && outputs.stream().anyMatch(AudioDevice::defaultDevice)) {
                assertTrue(outputs.getFirst().defaultDevice());
                assertEquals(1, outputs.stream().filter(AudioDevice::defaultDevice).count());
            }
            inputs.forEach(device -> assertEquals(AudioDevice.Direction.INPUT, device.direction()));
            outputs.forEach(device -> assertEquals(AudioDevice.Direction.OUTPUT, device.direction()));
        }

        private static List<AudioDevice> concat(List<? extends AudioDevice> first, List<? extends AudioDevice> second) {
            var all = new ArrayList<AudioDevice>(first);
            all.addAll(second);
            return all;
        }

        @Test
        @DisplayName("finds a device again by its id, and nothing for an unknown id")
        void lookup() throws CaptureException {
            var outputs = AudioDevices.outputs();
            Skip.unlessDevice(!outputs.isEmpty(), "audio-output", "no output");
            var first = outputs.getFirst();
            assertEquals(first.id(), AudioDevices.output(first.id()).orElseThrow().id());
            assertTrue(AudioDevices.output("{0.0.0.00000000}.{00000000-0000-0000-0000-000000000000}").isEmpty());
            assertTrue(AudioDevices.input(first.id()).isEmpty(), "an output id must not resolve to an input");
        }

        @Test
        @DisplayName("the endpoints are listed with the bus and the container that tell a Bluetooth headset's apart, no other being one")
        void headsetEndpoints() throws CaptureException {
            var endpoints = Apartment.call("smalt-test-endpoints", WasapiHeadset::endpoints);
            var ids = new HashSet<String>();
            for (var endpoint : endpoints) {
                assertTrue(ids.add(endpoint.id()));
                assertNotNull(endpoint.enumerator());
                assertTrue(endpoint.container() != null && endpoint.container().matches("[0-9a-f]{32}"), endpoint.container());
                assertEquals(endpoint.container() != null && endpoints.stream().anyMatch(other -> other.enumerator().startsWith("BTH")
                        && other.container().equals(endpoint.container())), WasapiHeadset.containerOf(endpoints, endpoint.id()) != null);
            }
            for (var device : AudioDevices.outputs()) {
                assertTrue(ids.contains(device.id()), device.name());
            }
            for (var device : AudioDevices.inputs()) {
                System.out.println("  a stream records from " + device.name() + ": " + recording(device));
            }
            System.out.println(endpoints.size() + " endpoints on the buses " + endpoints.stream().map(WasapiHeadset.Endpoint::enumerator)
                    .distinct().toList());
        }
    }

    @Nested
    @DisplayName("robustness")
    class Robustness {
        @Test
        @DisplayName("reports an unavailable device when the device does not exist")
        void missingDevice() {
            var missing = new AudioDevice.Input("{0.0.1.00000000}.{00000000-0000-0000-0000-000000000000}", "missing", false, List.of());
            var failure = assertThrows(CaptureException.DeviceUnavailable.class, () -> AudioDevices.openCapture(missing, AudioStreamOptions.forVoice()));
            System.out.println("missing device: " + failure.getMessage());
            var missingOutput = new AudioDevice.Output("{0.0.0.00000000}.{00000000-0000-0000-0000-000000000000}", "missing", false, List.of());
            assertThrows(CaptureException.DeviceUnavailable.class, () -> AudioDevices.openPlayback(missingOutput, AudioStreamOptions.forVoice()));
            assertEquals(List.of(), audioThreads());
        }

        @Test
        @DisplayName("opens and closes capture and playback 20 times without leaking a thread")
        void openCloseCycles() throws CaptureException, InterruptedException {
            var input = AudioDevices.defaultInput();
            var output = AudioDevices.defaultOutput();
            Skip.unlessDevice(input.isPresent() || output.isPresent(), "audio", "no audio device");
            var start = System.nanoTime();
            for (var i = 0; i < 20; i++) {
                if (input.isPresent()) {
                    try (var session = AudioDevices.openCapture(input.get(), AudioStreamOptions.forVoice())) {
                        if (i % 5 == 0) {
                            var frame = new short[session.periodFrames() * session.channels()];
                            assertEquals(session.periodFrames(), session.read(frame, 0, session.periodFrames()));
                        }
                    }
                }
                if (output.isPresent()) {
                    try (var session = AudioDevices.openPlayback(output.get(), AudioStreamOptions.forVoice())) {
                        session.write(new short[session.periodFrames()], 0, session.periodFrames());
                    }
                }
            }
            System.out.println("20 open/close cycles in " + Duration.ofNanos(System.nanoTime() - start).toMillis() + " ms");
            assertEquals(List.of(), audioThreads());
        }

        @Test
        @DisplayName("a close from another thread ends a blocked read, and later reads report the end")
        void closeUnblocksRead() throws CaptureException, InterruptedException {
            var cable = cableInput();
            Skip.unlessDevice(cable.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            var session = AudioDevices.openLoopback(cable.get(), AudioStreamOptions.forVoice());
            var result = new AtomicInteger(Integer.MIN_VALUE);
            var reader = Thread.ofPlatform().start(() -> {
                try {
                    // ten seconds: far more than arrives before the close
                    result.set(session.read(new float[160_000], 0, 160_000));
                } catch (InterruptedException exception) {
                    result.set(Integer.MAX_VALUE);
                } catch (CaptureException exception) {
                    throw new AssertionError(exception);
                }
            });
            Thread.sleep(200);
            session.close();
            reader.join(2_000);
            assertFalse(reader.isAlive());
            assertTrue(result.get() == -1 || (result.get() >= 0 && result.get() < 160_000), "read returned " + result.get());
            assertNull(session.read());
            assertEquals(-1, session.read(new short[160], 0, 160));
            assertEquals(List.of(), audioThreads());
        }

        @Test
        @DisplayName("an interrupt ends a blocked read promptly and leaves the session usable")
        void interruptedRead() throws CaptureException, InterruptedException {
            var input = AudioDevices.defaultInput();
            Skip.unlessDevice(input.isPresent(), "audio-input", "no input");
            try (var session = AudioDevices.openCapture(input.get(), AudioStreamOptions.forVoice())) {
                var outcome = new AtomicReference<Object>();
                var reader = Thread.ofPlatform().start(() -> {
                    try {
                        var count = session.read(new float[160_000], 0, 160_000);
                        outcome.set(Thread.currentThread().isInterrupted() ? "partial " + count : "complete " + count);
                    } catch (Throwable throwable) {
                        outcome.set(throwable);
                    }
                });
                Thread.sleep(100);
                reader.interrupt();
                reader.join(2_000);
                assertFalse(reader.isAlive());
                var result = outcome.get();
                assertTrue(result instanceof InterruptedException || (result instanceof String text && text.startsWith("partial ")),
                        "outcome " + result);
                assertNotNull(session.read());
            }
        }

        @Test
        @DisplayName("opens the loopback of an output with the default options")
        void defaultLoopback() throws CaptureException, InterruptedException {
            var output = AudioDevices.defaultOutput();
            Skip.unlessDevice(output.isPresent(), "audio-output", "no output");
            var defaults = AudioStreamOptions.defaults();
            try (var session = AudioDevices.openLoopback(output.get())) {
                assertEquals(output.get(), session.device());
                assertTrue(session.sampleRate() > 0);
                assertTrue(session.periodFrames() >= session.sampleRate() * defaults.period().toNanos() / 1_000_000_000L / 2,
                        "period frames " + session.periodFrames());
            }
            assertEquals(List.of(), audioThreads());
        }

        @Test
        @DisplayName("rejects an exclusive loopback")
        void exclusiveLoopback() throws CaptureException {
            var output = AudioDevices.defaultOutput();
            Skip.unlessDevice(output.isPresent(), "audio-output", "no output");
            assertThrows(CaptureException.Unsupported.class,
                    () -> AudioDevices.openLoopback(output.get(),
                            AudioStreamOptions.forVoice().toBuilder().shareMode(AudioShareMode.EXCLUSIVE).build()));
        }

        @Test
        @DisplayName("registers and unregisters for device notifications")
        void listeners() {
            AudioDeviceListener first = event -> System.out.println("event " + event);
            AudioDeviceListener second = event -> {
            };
            assertDoesNotThrow(() -> AudioDevices.addListener(first));
            assertDoesNotThrow(() -> AudioDevices.addListener(second));
            assertTrue(audioThreads().contains("smalt-audio-notifications"));
            AudioDevices.removeListener(first);
            AudioDevices.removeListener(second);
            AudioDevices.removeListener(second);
            assertEquals(List.of(), audioThreads());
        }
    }

    @Nested
    @DisplayName("microphone")
    class Microphone {
        @Test
        @DisplayName("captures 10 ms frames of 16 kHz mono with increasing timestamps and a plausible delay")
        void captureVoice() throws CaptureException, InterruptedException {
            var input = AudioDevices.defaultInput();
            Skip.unlessDevice(input.isPresent(), "audio-input", "no input");
            try (var session = AudioDevices.openCapture(input.get(), AudioStreamOptions.forVoice())) {
                assertEquals(16_000, session.sampleRate());
                assertEquals(1, session.channels());
                assertEquals(160, session.periodFrames());
                assertEquals(VoiceProcessingState.OFF, session.voiceProcessing());
                var previous = -1L;
                var start = System.nanoTime();
                var delays = new ArrayList<Long>();
                for (var i = 0; i < 100; i++) {
                    var buffer = session.read();
                    assertNotNull(buffer);
                    assertEquals(160, buffer.frames());
                    var timestamp = session.timestampMicros();
                    assertTrue(timestamp > previous, "timestamps must increase");
                    if (previous >= 0) {
                        assertTrue(Math.abs(timestamp - previous - 10_000) < 3_000, "10 ms apart: " + (timestamp - previous));
                    }
                    previous = timestamp;
                    delays.add(session.delayMicros());
                }
                var elapsed = Duration.ofNanos(System.nanoTime() - start);
                System.out.println("captured 1 s from " + input.get().name() + " in " + elapsed.toMillis() + " ms, latency "
                                   + session.latencyMicros() + " us, delays (us) " + delays.subList(90, 100) + ", overruns " + session.overruns());
                assertTrue(elapsed.toMillis() > 800 && elapsed.toMillis() < 1_500, "paced by the device: " + elapsed);
                assertTrue(delays.getLast() < 200_000, "delay " + delays.getLast());
            }
        }

        @Test
        @DisplayName("captures at the device's own format by default")
        void captureNative() throws CaptureException, InterruptedException {
            var input = AudioDevices.defaultInput();
            Skip.unlessDevice(input.isPresent(), "audio-input", "no input");
            var mix = input.get().formats().getFirst();
            try (var session = AudioDevices.openCapture(input.get())) {
                assertEquals(mix.sampleRate(), session.sampleRate());
                assertEquals(mix.channels(), session.channels());
                assertNotNull(session.read());
            }
        }

        @Test
        @DisplayName("asks for a short engine period at the native format")
        void lowLatency() throws CaptureException, InterruptedException {
            var input = AudioDevices.defaultInput();
            Skip.unlessDevice(input.isPresent(), "audio-input", "no input");
            var options = AudioStreamOptions.forRealtime().toBuilder().period(Duration.ofMillis(3)).latency(Duration.ofMillis(3))
                    .build();
            try (var session = AudioDevices.openCapture(input.get(), options)) {
                for (var i = 0; i < 50; i++) {
                    assertNotNull(session.read());
                }
                System.out.println("low-latency capture of " + input.get().name() + ": device buffer " + session.latencyMicros()
                                   + " us, delay " + session.delayMicros() + " us");
            }
        }
    }

    @Nested
    @DisplayName("playback")
    class Playback {
        @Test
        @DisplayName("counts underruns once the writer stops, and reports a delay within the queue plus the device buffer")
        void underruns() throws CaptureException, InterruptedException {
            var output = cableOrDefaultOutput();
            Skip.unlessDevice(output.isPresent(), "audio-output", "no output");
            try (var session = AudioDevices.openPlayback(output.get(), AudioStreamOptions.forVoice())) {
                var silence = new short[session.periodFrames()];
                assertEquals(0, session.underruns());
                for (var i = 0; i < 5; i++) {
                    session.write(silence, 0, silence.length);
                }
                var delay = session.delayMicros();
                System.out.println("playback on " + output.get().name() + ": device buffer " + session.latencyMicros() + " us, delay after 50 ms queued "
                                   + delay + " us");
                assertTrue(delay > 0 && delay < 500_000, "delay " + delay);
                session.drain();
                assertEquals(0, session.queued());
                Thread.sleep(200);
                assertTrue(session.underruns() > 0, "silence after the last write counts");
            }
        }

        @Test
        @DisplayName("blocks a write while the queue is full")
        void backpressure() throws CaptureException, InterruptedException {
            var output = cableOrDefaultOutput();
            Skip.unlessDevice(output.isPresent(), "audio-output", "no output");
            try (var session = AudioDevices.openPlayback(output.get(), AudioStreamOptions.forVoice())) {
                var second = new short[16_000];
                var start = System.nanoTime();
                assertEquals(16_000, session.write(second, 0, 16_000));
                var elapsed = Duration.ofNanos(System.nanoTime() - start).toMillis();
                // a second of audio through a 60 ms queue takes about a second minus the queue
                assertTrue(elapsed > 800, "write returned after " + elapsed + " ms");
                assertTrue(session.queued() <= session.bufferFrames());
            }
        }

        @Test
        @DisplayName("rejects a buffer of another format")
        void wrongBuffer() throws CaptureException, InterruptedException {
            var output = AudioDevices.defaultOutput();
            Skip.unlessDevice(output.isPresent(), "audio-output", "no output");
            try (var session = AudioDevices.openPlayback(output.get(), AudioStreamOptions.forVoice())) {
                var stereo = new com.github.auties00.smalt.audio.AudioBuffer(com.github.auties00.smalt.audio.ChannelLayout.STEREO, 16_000, 160);
                assertThrows(IllegalArgumentException.class, () -> session.write(stereo));
            }
        }
    }

    @Nested
    @DisplayName("virtual cable loopback")
    class Cable {
        @Test
        @DisplayName("captures a 1 kHz tone played on the cable at 16 kHz mono")
        void tone() throws CaptureException, InterruptedException {
            var render = cableInput();
            var capture = cableOutput();
            Skip.unlessDevice(render.isPresent() && capture.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            var failure = new AtomicReference<Throwable>();
            var options = AudioStreamOptions.forVoice().toBuilder().bufferDuration(Duration.ofSeconds(1)).build();
            try (var player = AudioDevices.openPlayback(render.get(), AudioStreamOptions.forVoice());
                 var recorder = AudioDevices.openCapture(capture.get(), options)) {
                var writer = playTone(player, 1_000, failure);
                try {
                    var settle = new float[16_000 / 4];
                    recorder.read(settle, 0, settle.length);
                    var captured = new float[16_000 / 2];
                    assertEquals(captured.length, recorder.read(captured, 0, captured.length));
                    var ratio = toneRatio(captured, captured.length, 16_000, 1_000);
                    var rms = 0.0;
                    for (var sample : captured) {
                        rms += sample * sample;
                    }
                    rms = Math.sqrt(rms / captured.length);
                    System.out.println("cable tone: 1 kHz power ratio " + ratio + ", rms " + rms + " (0.354 sent), underruns "
                                       + player.underruns() + ", overruns " + recorder.overruns());
                    assertEquals(0, recorder.overruns(), "no capture lost with a 1 s queue");
                    assertTrue(ratio > 0.9, "the 1 kHz tone dominates: " + ratio);
                    assertTrue(rms > 0.2 && rms < 0.5, "rms " + rms);
                } finally {
                    writer.interrupt();
                    player.close();
                    writer.join(2_000);
                }
            }
            assertNull(failure.get());
        }

        @Test
        @DisplayName("captures the tone through the WASAPI loopback of the render endpoint")
        void loopbackTap() throws CaptureException, InterruptedException {
            var render = cableInput();
            Skip.unlessDevice(render.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            var failure = new AtomicReference<Throwable>();
            var options = AudioStreamOptions.forVoice().toBuilder().bufferDuration(Duration.ofSeconds(1)).build();
            try (var player = AudioDevices.openPlayback(render.get(), AudioStreamOptions.forVoice());
                 var tap = AudioDevices.openLoopback(render.get(), options)) {
                assertEquals(render.get(), tap.device());
                var writer = playTone(player, 700, failure);
                try {
                    var settle = new float[16_000 / 4];
                    tap.read(settle, 0, settle.length);
                    var captured = new float[16_000 / 2];
                    assertEquals(captured.length, tap.read(captured, 0, captured.length));
                    var ratio = toneRatio(captured, captured.length, 16_000, 700);
                    System.out.println("loopback tap: 700 Hz power ratio " + ratio + ", overruns " + tap.overruns());
                    assertTrue(ratio > 0.9, "the 700 Hz tone dominates: " + ratio);
                } finally {
                    writer.interrupt();
                    player.close();
                    writer.join(2_000);
                }
            }
            assertNull(failure.get());
        }

        @Test
        @DisplayName("an endpoint is in use exactly while a stream records from it, as the headset watch looks")
        void recordingEndpoint() throws CaptureException, InterruptedException {
            var capture = cableOutput();
            Skip.unlessDevice(capture.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            assertFalse(recording(capture.get()));
            try (var session = AudioDevices.openCapture(capture.get(), AudioStreamOptions.forVoice())) {
                session.read(new float[1_600], 0, 1_600);
                assertTrue(recording(capture.get()));
            }
            assertFalse(recording(capture.get()));
        }

        @Test
        @DisplayName("captures the cable exclusively when the driver allows it")
        void exclusive() throws CaptureException, InterruptedException {
            var capture = cableOutput();
            Skip.unlessDevice(capture.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            var device = capture.get();
            var native_ = device.formats().stream().skip(1).findFirst();
            Skip.unlessDevice(native_.isPresent(), "audio-exclusive", "the cable lists no exclusive format");
            var format = native_.get();
            var options = AudioStreamOptions.forRealtime().toBuilder().sampleRate(format.sampleRate()).channels(format.channels())
                    .shareMode(AudioShareMode.EXCLUSIVE).build();
            try (var session = AudioDevices.openCapture(device, options)) {
                for (var i = 0; i < 20; i++) {
                    assertNotNull(session.read());
                }
                System.out.println("exclusive capture at " + format + ": device buffer " + session.latencyMicros() + " us");
            } catch (CaptureException.Unsupported exception) {
                Skip.unlessDevice(false, "audio-exclusive", exception.getMessage());
            }
        }

        @Test
        @DisplayName("measures the click round trip against the delays the sessions report")
        void latencyHarness() throws CaptureException, InterruptedException {
            var render = cableInput();
            var capture = cableOutput();
            Skip.unlessDevice(render.isPresent() && capture.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            var options = AudioStreamOptions.forVoice();
            var recorderOptions = options.toBuilder().bufferDuration(Duration.ofSeconds(1)).build();
            try (var player = AudioDevices.openPlayback(render.get(), options);
                 var recorder = AudioDevices.openCapture(capture.get(), recorderOptions)) {
                var frames = player.periodFrames();
                var silence = new float[frames];
                var click = new float[frames];
                click[0] = 0.9f;
                var expectedPlay = new long[5];
                var playDelays = new long[5];
                var captureDelays = new long[5];
                var captured = new long[5];
                var found = new AtomicInteger();
                // the cable keeps the last audio a previous session played and replays it to a new capture
                // stream, so a spike captured before the first click was handed over is not a click
                var firstClickWritten = new AtomicLong(Long.MAX_VALUE);
                var stale = new AtomicInteger();
                var failure = new AtomicReference<Throwable>();
                var listener = Thread.ofPlatform().start(() -> {
                    var chunk = new float[recorder.periodFrames()];
                    try {
                        while (found.get() < captured.length) {
                            if (recorder.read(chunk, 0, chunk.length) < chunk.length) {
                                return;
                            }
                            var captureDelay = recorder.delayMicros();
                            var firstFrameNanos = System.nanoTime() - captureDelay * 1_000;
                            for (var i = 0; i < chunk.length; i++) {
                                if (Math.abs(chunk[i]) > 0.3f) {
                                    var at = firstFrameNanos + i * 1_000_000_000L / recorder.sampleRate();
                                    if (at < firstClickWritten.get()) {
                                        stale.incrementAndGet();
                                        break;
                                    }
                                    captureDelays[found.get()] = captureDelay;
                                    captured[found.getAndIncrement()] = at;
                                    break;
                                }
                            }
                        }
                    } catch (Throwable throwable) {
                        failure.set(throwable);
                    }
                });
                for (var i = 0; i < 3; i++) {
                    player.write(silence, 0, frames);
                }
                for (var n = 0; n < expectedPlay.length; n++) {
                    for (var i = 0; i < 30; i++) {
                        player.write(silence, 0, frames);
                    }
                    playDelays[n] = player.delayMicros();
                    var now = System.nanoTime();
                    expectedPlay[n] = now + playDelays[n] * 1_000;
                    if (n == 0) {
                        firstClickWritten.set(now);
                    }
                    player.write(click, 0, frames);
                }
                for (var i = 0; i < 50 && found.get() < captured.length; i++) {
                    player.write(silence, 0, frames);
                }
                listener.join(5_000);
                assertNull(failure.get());
                assertEquals(captured.length, found.get(), "every click was captured");
                var errors = new ArrayList<Long>();
                for (var n = 0; n < captured.length; n++) {
                    errors.add((captured[n] - expectedPlay[n]) / 1_000);
                }
                System.out.println("click round trip: capture time minus predicted play time (us) " + errors
                                   + "; includes the cable's own latency; playback delays (us) "
                                   + Arrays.toString(playDelays) + ", capture delays (us) "
                                   + Arrays.toString(captureDelays) + ", player buffer "
                                   + player.latencyMicros() + " us, recorder buffer " + recorder.latencyMicros()
                                   + " us; spikes captured before the first click (the cable's stale audio): " + stale.get());
                for (var error : errors) {
                    assertTrue(Math.abs(error) < 300_000, "prediction off by " + error + " us");
                }
                var spread = errors.stream().mapToLong(Long::longValue).max().orElseThrow()
                             - errors.stream().mapToLong(Long::longValue).min().orElseThrow();
                assertTrue(spread < 25_000, "the prediction is stable to 25 ms: spread " + spread + " us");
            }
        }

        @Test
        @DisplayName("lists formats whose encodings are known")
        void formats() throws CaptureException {
            var capture = cableOutput();
            Skip.unlessDevice(capture.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            for (var format : capture.get().formats()) {
                assertNotNull(format.sampleFormat());
                assertTrue(format.frameBytes() >= format.channels() * AudioSampleFormat.PCM_S16.bytes());
            }
        }
    }

    /**
     * Reads frames into an array for at most a timeout, from another thread, closing the session when the
     * time is up; a loopback of processes that play nothing delivers nothing.
     *
     * @return the frames read before the timeout
     */
    private static int timedRead(AudioCaptureSession session, float[] samples, Duration timeout) throws CaptureException, InterruptedException {
        var count = new AtomicInteger();
        var failure = new AtomicReference<Exception>();
        var reader = Thread.ofPlatform().daemon().start(() -> {
            try {
                var frames = samples.length / session.channels();
                while (count.get() < frames) {
                    var read = session.read(samples, count.get() * session.channels(), frames - count.get());
                    if (read <= 0) {
                        return;
                    }
                    count.addAndGet(read);
                }
            } catch (InterruptedException exception) {
                // stopped
            } catch (RuntimeException | CaptureException exception) {
                failure.set(exception);
            }
        });
        reader.join(timeout);
        if (reader.isAlive()) {
            session.close();
            reader.join(Duration.ofSeconds(2));
        }
        switch (failure.get()) {
            case null -> { }
            case CaptureException exception -> throw exception;
            case RuntimeException exception -> throw exception;
            default -> throw new AssertionError(failure.get());
        }
        return count.get();
    }

    @Nested
    @DisplayName("process loopback, voice processing and endpoint volume on the cable")
    class ProcessesAndControls {
        @Test
        @DisplayName("the loopback of this process tree holds its tone, the loopback without it does not")
        void processLoopback() throws CaptureException, InterruptedException {
            var render = cableInput();
            Skip.unlessDevice(render.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            var failure = new AtomicReference<Throwable>();
            var options = AudioStreamOptions.forVoice().toBuilder().bufferDuration(Duration.ofSeconds(2)).build();
            var self = ProcessHandle.current();
            try (var player = AudioDevices.openPlayback(render.get(), AudioStreamOptions.forVoice())) {
                var writer = playTone(player, 700, failure);
                try {
                    try (var own = AudioDevices.openProcessLoopback(self, ProcessLoopbackMode.INCLUDE_TREE, options)) {
                        assertEquals("process-loopback:include:" + self.pid(), own.device().id());
                        assertEquals(16_000, own.sampleRate());
                        assertEquals(1, own.channels());
                        var settle = new float[16_000 / 4];
                        assertEquals(settle.length, timedRead(own, settle, Duration.ofSeconds(3)));
                        var captured = new float[16_000 / 2];
                        assertEquals(captured.length, timedRead(own, captured, Duration.ofSeconds(3)));
                        var ratio = toneRatio(captured, captured.length, 16_000, 700);
                        System.out.println("process loopback of this process: 700 Hz power ratio " + ratio);
                        assertTrue(ratio > 0.9, "the 700 Hz tone of this process dominates: " + ratio);
                    }
                    try (var others = AudioDevices.openProcessLoopback(self, ProcessLoopbackMode.EXCLUDE_TREE, options)) {
                        assertEquals("process-loopback:exclude:" + self.pid(), others.device().id());
                        var captured = new float[16_000 / 2];
                        var frames = timedRead(others, captured, Duration.ofSeconds(3));
                        var ratio = frames == 0 ? 0 : toneRatio(captured, frames, 16_000, 700);
                        var rms = 0.0;
                        for (var i = 0; i < frames; i++) {
                            rms += captured[i] * captured[i];
                        }
                        rms = frames == 0 ? 0 : Math.sqrt(rms / frames);
                        System.out.println("process loopback without this process: " + frames + " frames, 700 Hz ratio " + ratio
                                           + ", rms " + rms);
                        // what other processes play may hold anything, but not this process's tone at its level (0.354 rms)
                        assertTrue(rms < 0.354 / 2 || ratio < 0.5, "the tone of this process is left out: rms " + rms + ", ratio " + ratio);
                    }
                } finally {
                    writer.interrupt();
                    player.close();
                    writer.join(2_000);
                }
            }
            assertNull(failure.get());
        }

        @Test
        @DisplayName("the loopback of a silent child process tree records nothing of this process's tone")
        void childTree() throws Exception {
            var render = cableInput();
            Skip.unlessDevice(render.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            var child = new ProcessBuilder("ping", "-n", "30", "127.0.0.1").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            var failure = new AtomicReference<Throwable>();
            try (var player = AudioDevices.openPlayback(render.get(), AudioStreamOptions.forVoice())) {
                var writer = playTone(player, 700, failure);
                try (var loopback = AudioDevices.openProcessLoopback(child.toHandle(), ProcessLoopbackMode.INCLUDE_TREE,
                        AudioStreamOptions.forVoice().toBuilder().bufferDuration(Duration.ofSeconds(2)).build())) {
                    assertEquals("process-loopback:include:" + child.pid(), loopback.device().id());
                    var captured = new float[16_000 / 2];
                    var frames = timedRead(loopback, captured, Duration.ofSeconds(2));
                    var peak = 0f;
                    for (var i = 0; i < frames; i++) {
                        peak = Math.max(peak, Math.abs(captured[i]));
                    }
                    assertTrue(peak < 0.01f, "the child plays nothing: " + frames + " frames, peak " + peak);
                } finally {
                    writer.interrupt();
                    player.close();
                    writer.join(2_000);
                }
            } finally {
                child.destroy();
                child.waitFor();
            }
            assertNull(failure.get());
        }

        @Test
        @DisplayName("a capture with voice processing joins the communications category and records the cable's tone")
        void voiceProcessing() throws CaptureException, InterruptedException {
            var render = cableInput();
            var capture = cableOutput();
            Skip.unlessDevice(render.isPresent() && capture.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            var failure = new AtomicReference<Throwable>();
            var options = AudioStreamOptions.forVoice().toBuilder().voiceProcessing(true).bufferDuration(Duration.ofSeconds(1)).build();
            try (var player = AudioDevices.openPlayback(render.get(), AudioStreamOptions.forVoice());
                 var recorder = AudioDevices.openCapture(capture.get(), options)) {
                assertEquals(16_000, recorder.sampleRate());
                assertEquals(1, recorder.channels());
                // the cable's driver has no communications effects, and the stream lists them on every supported Windows
                assertEquals(VoiceProcessingState.NOT_APPLIED, recorder.voiceProcessing());
                var writer = playTone(player, 1_000, failure);
                try {
                    var settle = new float[16_000 / 4];
                    recorder.read(settle, 0, settle.length);
                    var captured = new float[16_000 / 2];
                    assertEquals(captured.length, recorder.read(captured, 0, captured.length));
                    var ratio = toneRatio(captured, captured.length, 16_000, 1_000);
                    System.out.println("voice processing capture of the cable: 1 kHz power ratio " + ratio + ", "
                                       + recorder.voiceProcessing());
                    // the cable's driver has no communications effects, so its tone passes unchanged
                    assertTrue(ratio > 0.9, "the 1 kHz tone dominates: " + ratio);
                } finally {
                    writer.interrupt();
                    player.close();
                    writer.join(2_000);
                }
            }
            assertNull(failure.get());
        }

        @Test
        @DisplayName("the master volume and mute of both cable endpoints are read back as set, and restored")
        void volumeAndMute() throws CaptureException {
            var render = cableInput();
            var capture = cableOutput();
            Skip.unlessDevice(render.isPresent() && capture.isPresent(), "audio-loopback", "no VB-Audio Virtual Cable");
            for (AudioDevice device : List.of(render.get(), capture.get())) {
                var volume = AudioDevices.volume(device);
                var muted = AudioDevices.muted(device);
                assertTrue(volume >= 0 && volume <= 1, device.name() + " volume " + volume);
                try {
                    for (var level : new float[]{0.25f, 0.5f, 1f, 0f}) {
                        AudioDevices.setVolume(device, level);
                        assertEquals(level, AudioDevices.volume(device), 1e-4, device.name() + " volume");
                    }
                    AudioDevices.setMuted(device, !muted);
                    assertEquals(!muted, AudioDevices.muted(device), device.name() + " mute");
                    AudioDevices.setMuted(device, muted);
                    assertEquals(muted, AudioDevices.muted(device), device.name() + " mute");
                } finally {
                    AudioDevices.setVolume(device, volume);
                    AudioDevices.setMuted(device, muted);
                }
                assertEquals(volume, AudioDevices.volume(device), 1e-4, device.name() + " restored");
            }
        }

        @Test
        @DisplayName("an endpoint that is gone is unavailable")
        void missingEndpoint() {
            var gone = new AudioDevice.Output("{0.0.0.00000000}.{00000000-0000-0000-0000-000000000000}", "gone", false, List.of());
            assertThrows(CaptureException.DeviceUnavailable.class, () -> AudioDevices.volume(gone));
            assertThrows(CaptureException.DeviceUnavailable.class, () -> AudioDevices.setMuted(gone, true));
        }
    }
}

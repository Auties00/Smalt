package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opens captures with voice processing of the input of the loopback pair named by {@code smalt.test.audioLoopback}
 * (CI provisions BlackHole, the default input and output): the session runs through the voice processing unit and
 * reports its processing applied, and a capture without it reports it off; while another output (CI provisions a second
 * BlackHole) is the default, the unit takes its echo from the wrong one and the session reports it not applied. While a
 * playback plays a tone into the
 * pair's output, it prints how much quieter the tone reaches a voice capture than a plain one, which is how much of the
 * output's echo the unit cancels.
 */
@Timeout(120)
@DisplayName("CoreAudio captures with voice processing (live)")
class CoreAudioVoiceLiveTest {
    private static final double FREQUENCY = 1_000;

    private static final AudioStreamOptions VOICE = AudioStreamOptions.forVoice().toBuilder().voiceProcessing(true).build();

    @BeforeAll
    static void requireMac() {
        Skip.unless(System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("mac"), "platform:macos",
                "the macOS backend runs only on macOS");
        Skip.unless(Boolean.parseBoolean(Skip.setting("smalt.capture.live", "SMALT_CAPTURE_LIVE")), "opt-in:capture-live",
                "set -Dsmalt.capture.live=true (or SMALT_CAPTURE_LIVE=true) to open devices");
    }

    private static <D extends AudioDevice> D find(List<D> devices, int part) {
        var parts = Skip.setting("smalt.test.audioLoopback", "SMALT_TEST_AUDIO_LOOPBACK").split("\\|", -1);
        var name = parts.length == 2 ? parts[part].toLowerCase(Locale.ROOT) : null;
        var device = devices.stream().filter(found -> name != null && found.name().toLowerCase(Locale.ROOT).contains(name)).findFirst();
        Skip.unlessDevice(device.isPresent(), "audio-loopback", "no loopback pair; set smalt.test.audioLoopback");
        return device.orElseThrow();
    }

    private static Thread play(AudioPlaybackSession player, AtomicReference<Throwable> failure) {
        return Thread.ofPlatform().daemon().start(() -> {
            var frames = player.periodFrames();
            var channels = player.channels();
            var samples = new float[frames * channels];
            try {
                for (var position = 0L; ; position += frames) {
                    for (var index = 0; index < samples.length; index++) {
                        var frame = position + index / channels;
                        samples[index] = (float) (0.5 * Math.sin(2 * Math.PI * FREQUENCY * frame / player.sampleRate()));
                    }
                    if (player.write(samples, 0, frames) < frames) {
                        return;
                    }
                }
            } catch (CaptureException | InterruptedException exception) {
                failure.set(exception);
            }
        });
    }

    /** Returns the power of the tone in a mono signal (Goertzel), relative to a full-scale sine. */
    private static double tonePower(float[] mono, int rate) {
        var coefficient = 2 * Math.cos(2 * Math.PI * FREQUENCY / rate);
        double s1 = 0;
        double s2 = 0;
        for (var sample : mono) {
            var s0 = sample + coefficient * s1 - s2;
            s2 = s1;
            s1 = s0;
        }
        return 4 * (s1 * s1 + s2 * s2 - coefficient * s1 * s2) / ((double) mono.length * mono.length);
    }

    /** Reads three seconds, so that an echo canceller converges, and returns the tone's power in the last second. */
    private static double lastSecond(AudioCaptureSession session) throws CaptureException, InterruptedException {
        var second = new float[session.sampleRate() * session.channels()];
        for (var index = 0; index < 3; index++) {
            assertEquals(session.sampleRate(), session.read(second, 0, session.sampleRate()));
        }
        return tonePower(second, session.sampleRate());
    }

    @Test
    @DisplayName("a capture with voice processing reports it applied, one without it off")
    void state() throws CaptureException, InterruptedException {
        var input = find(AudioDevices.inputs(), 1);
        try (var session = AudioDevices.openCapture(input, VOICE)) {
            assertEquals(1, session.channels());
            assertNotNull(session.read());
            assertEquals(VoiceProcessingState.APPLIED, session.voiceProcessing());
        }
        try (var session = AudioDevices.openCapture(input, AudioStreamOptions.forVoice())) {
            assertNotNull(session.read());
            assertEquals(VoiceProcessingState.OFF, session.voiceProcessing());
        }
    }

    /** Reads until the session reports a state, within five seconds. */
    private static void await(AudioCaptureSession session, VoiceProcessingState state) throws CaptureException, InterruptedException {
        var deadline = System.nanoTime() + 5_000_000_000L;
        while (session.voiceProcessing() != state) {
            assertTrue(System.nanoTime() < deadline, "the session reports " + session.voiceProcessing() + ", not " + state);
            assertNotNull(session.read());
        }
    }

    @Test
    @DisplayName("a voice capture reports the echo uncancelled while another output is the default, and cancelled after it returns")
    void defaultOutput() throws CaptureException, InterruptedException {
        var input = find(AudioDevices.inputs(), 1);
        var output = find(AudioDevices.outputs(), 0);
        var other = AudioDevices.outputs().stream().filter(found -> !found.id().equals(output.id())).findFirst();
        Skip.unlessDevice(other.isPresent(), "audio-output", "no second output to make the default");
        var previous = CoreAudio.intProperty(CoreAudio.SYSTEM_OBJECT, CoreAudio.DEFAULT_OUTPUT_DEVICE, CoreAudio.SCOPE_GLOBAL, 0);
        var otherObject = CoreAudioDevices.resolve(other.get().id());
        try (var session = AudioDevices.openCapture(input, VOICE)) {
            assertNotNull(session.read());
            assertEquals(VoiceProcessingState.APPLIED, session.voiceProcessing());
            assertEquals(0, CoreAudio.setIntProperty(CoreAudio.SYSTEM_OBJECT, CoreAudio.DEFAULT_OUTPUT_DEVICE, CoreAudio.SCOPE_GLOBAL,
                    otherObject));
            await(session, VoiceProcessingState.NOT_APPLIED);
            assertEquals(0, CoreAudio.setIntProperty(CoreAudio.SYSTEM_OBJECT, CoreAudio.DEFAULT_OUTPUT_DEVICE, CoreAudio.SCOPE_GLOBAL,
                    previous));
            await(session, VoiceProcessingState.APPLIED);
        } finally {
            CoreAudio.setIntProperty(CoreAudio.SYSTEM_OBJECT, CoreAudio.DEFAULT_OUTPUT_DEVICE, CoreAudio.SCOPE_GLOBAL, previous);
        }
    }

    @Test
    @DisplayName("the tone a playback plays into the pair's output reaches a voice capture as the unit leaves it")
    void echo() throws CaptureException, InterruptedException {
        var output = find(AudioDevices.outputs(), 0);
        var input = find(AudioDevices.inputs(), 1);
        var failure = new AtomicReference<Throwable>();
        try (var player = AudioDevices.openPlayback(output, AudioStreamOptions.forVoice())) {
            var writer = play(player, failure);
            try {
                double plain;
                try (var session = AudioDevices.openCapture(input, AudioStreamOptions.forVoice())) {
                    plain = lastSecond(session);
                }
                double voice;
                VoiceProcessingState state;
                try (var session = AudioDevices.openCapture(input, VOICE)) {
                    voice = lastSecond(session);
                    state = session.voiceProcessing();
                }
                System.out.printf(Locale.ROOT, "tone of the output in the input of %s: %.1f dB without voice processing, "
                                               + "%.1f dB with it (%s), %.1f dB cancelled%n", input.name(),
                        10 * Math.log10(plain + 1e-20), 10 * Math.log10(voice + 1e-20), state,
                        10 * Math.log10((plain + 1e-20) / (voice + 1e-20)));
                assertEquals(VoiceProcessingState.APPLIED, state);
            } finally {
                player.close();
                writer.join(2_000);
            }
        }
        assertNull(failure.get());
    }
}

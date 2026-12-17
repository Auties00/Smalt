package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Changes the rate of the loopback pair named by {@code smalt.test.audioLoopback} (CI provisions BlackHole) while one
 * session plays to it and another records from it, as the profile switch of a Bluetooth headset does.
 */
@Timeout(120)
@DisplayName("CoreAudio sessions across a change of their device's format (live)")
class CoreAudioFormatChangeLiveTest {
    private static final double FREQUENCY = 1_000;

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

    private static int nominalRate(int object) {
        return (int) Math.round(CoreAudio.doubleProperty(object, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, 0));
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
        return energy == 0 ? 0 : 2 * (s1 * s1 + s2 * s2 - coefficient * s1 * s2) / (mono.length * energy);
    }

    @Test
    @DisplayName("a playback and a recording keep their format and their sound through the rates a headset switches between")
    void rateChange() throws CaptureException, InterruptedException {
        var output = find(AudioDevices.outputs(), 0);
        var input = find(AudioDevices.inputs(), 1);
        var object = CoreAudioDevices.resolve(output.id());
        var previous = nominalRate(object);
        var rates = new int[]{previous == 44_100 ? 48_000 : 44_100, 16_000, 8_000, previous};
        var failure = new AtomicReference<Throwable>();
        try (var player = AudioDevices.openPlayback(output, AudioStreamOptions.forVoice());
             var recorder = AudioDevices.openCapture(input, AudioStreamOptions.forVoice().toBuilder()
                     .bufferDuration(Duration.ofSeconds(2)).build())) {
            var writer = play(player, failure);
            try {
                for (var rate : rates) {
                    if (output.formats().stream().noneMatch(format -> format.sampleRate() == rate)) {
                        System.out.println("the device does not run at " + rate + " Hz");
                        continue;
                    }
                    assertEquals(0, CoreAudio.setDoubleProperty(object, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, rate));
                    var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                    var ratio = 0.0;
                    var samples = new float[4_000];
                    while (nominalRate(object) != rate || ratio < 0.9) {
                        assertTrue(System.nanoTime() < deadline, "no tone at " + rate + " Hz: ratio " + ratio);
                        assertEquals(4_000, recorder.read(samples, 0, 4_000));
                        ratio = toneRatio(samples, recorder.sampleRate());
                    }
                    System.out.println("device at " + rate + " Hz: tone ratio " + ratio + ", playback delay " + player.delayMicros() + " us");
                    assertEquals(16_000, player.sampleRate());
                    assertEquals(16_000, recorder.sampleRate());
                    assertTrue(player.queued() <= player.bufferFrames());
                    assertNull(failure.get());
                }
            } finally {
                player.close();
                writer.join(2_000);
                CoreAudio.setDoubleProperty(object, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, previous);
                Thread.sleep(500);
            }
        }
    }
}

package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Holds a call between two virtual cables: one voice plays on the default output, and another at the microphone, the
 * second cable. No echo joins them. The voice at the microphone has to come through, alone and while the other plays.
 *
 * <p>Whether an echo is cancelled is not judged: three rooms made of virtual devices gave the canceller no echo that
 * follows its sound by a steady time, as a real one does, so that nothing followed from an echo that stayed. It takes a
 * loudspeaker and a microphone (tools/harness/README.md, "What a person has to test").
 *
 * <p>It asks for the system's processing of calls, which lowers other programs on Windows and may leave its own volume
 * behind on Linux, so it runs on CI machines only.
 */
@Tag("harness")
@Tag("harness-live")
@DisplayName("Voice processing")
class VoiceLiveTest {
    private static final int RATE = LiveAudio.RATE;

    /** The seconds of the call: the near voice alone, and both. */
    private static final int NEAR = 6;

    private static final int BOTH = 6;

    /**
     * The most the level of the near voice may change, in decibels. Provisional: a gain control moves it on purpose, by
     * 5.9 on macOS 15.
     */
    private static final double NEAR_DECIBELS = 6;

    /** The least level of a voice that is there: it is sent at about -27 decibels. */
    private static final double SILENT_DECIBELS = -60;

    /** Returns a voice: pulses of a pitch through two resonances, in syllables. */
    private static float[] voice(double pitch, double first, double second, int frames) {
        var samples = new float[frames];
        double a1 = 0;
        double a2 = 0;
        double b1 = 0;
        double b2 = 0;
        var phase = 0.0;
        var peak = 0.0;
        for (var frame = 0; frame < frames; frame++) {
            var seconds = (double) frame / RATE;
            var syllable = Math.max(0, StrictMath.sin(2 * Math.PI * 1.9 * seconds));
            phase += pitch * (1 + 0.08 * StrictMath.sin(2 * Math.PI * 0.7 * seconds)) / RATE;
            var pulse = 0.0;
            if (phase >= 1) {
                phase -= 1;
                pulse = syllable;
            }
            var a = pulse + 2 * 0.985 * StrictMath.cos(2 * Math.PI * first / RATE) * a1 - 0.985 * 0.985 * a2;
            a2 = a1;
            a1 = a;
            var b = pulse + 2 * 0.985 * StrictMath.cos(2 * Math.PI * second / RATE) * b1 - 0.985 * 0.985 * b2;
            b2 = b1;
            b1 = b;
            samples[frame] = (float) (a + 0.6 * b);
            peak = Math.max(peak, Math.abs(samples[frame]));
        }
        for (var frame = 0; frame < frames; frame++) {
            samples[frame] *= (float) (0.3 / peak);
        }
        return samples;
    }

    private static void silence(float[] samples, int fromSecond, int toSecond) {
        for (var frame = fromSecond * RATE; frame < Math.min(samples.length, toSecond * RATE); frame++) {
            samples[frame] = 0;
        }
    }

    /**
     * What a capture heard in each part of the call, in decibels of full scale, and how much of it is exactly zero.
     *
     * @param outside the near voice alone as Java Sound recorded it, or NaN where it did not listen
     */
    private record Heard(double near, double both, double zeros, double outside, VoiceProcessingState state, boolean steady) {
        @Override
        public String toString() {
            return String.format(Locale.ROOT, "near voice alone %.1f dB, both %.1f dB, %.0f %% exact zeros, %s", near, both, 100 * zeros, state);
        }
    }

    private static double level(float[] samples, double from, double to) {
        var energy = 0.0;
        var first = (int) (from * RATE);
        var last = Math.min(samples.length, (int) (to * RATE));
        for (var frame = first; frame < last; frame++) {
            energy += samples[frame] * (double) samples[frame];
        }
        return 10 * StrictMath.log10(energy / Math.max(1, last - first) + 1e-20);
    }

    private static Heard call(LiveAudio cable, AudioDevice.Output room, AudioDevice.Input microphone, float[] far, float[] near,
                              boolean processed) throws Exception {
        var options = AudioStreamOptions.builder().sampleRate(RATE).channels(1).voiceProcessing(processed).build();
        try (var loudspeaker = SoundTool.player(cable.output(), new float[][]{far, far}, RATE);
             var voice = SoundTool.player(room, new float[][]{near, near}, RATE);
             var second = processed ? null : SoundTool.recorder(microphone, RATE);
             var recording = new Recording(AudioDevices.openCapture(microphone, options))) {
            Thread.sleep(1_000);
            if (second != null) {
                second.go();
            }
            var start = recording.frames();
            loudspeaker.go();
            voice.go();
            // the state once the voice has begun, and at the end
            Thread.sleep(2_000);
            var early = recording.session().voiceProcessing();
            Thread.sleep((NEAR + BOTH - 2) * 1_000L);
            var state = recording.session().voiceProcessing();
            var sound = recording.sound(start)[0];
            var zeros = 0;
            for (var sample : sound) {
                zeros += sample == 0 ? 1 : 0;
            }
            // the ends of each part are left out: the players start a moment apart, and a canceller has to learn first
            return new Heard(level(sound, 2, NEAR - 0.5), level(sound, NEAR + 1.5, NEAR + BOTH - 0.5), (double) zeros / sound.length,
                    second == null ? Double.NaN : level(second.recorded()[0], 2, NEAR - 0.5), state, early == state);
        }
    }

    @TestFactory
    @DisplayName("the voice at the microphone comes through, and the state of the processing holds (CI)")
    Stream<DynamicTest> call() throws Exception {
        return Check.of(VoiceLiveTest.class).cases("voice", List.of(new Case<>("capture", "near-voice", true),
                new Case<>("capture", "echo", false)), (judged, run) -> {
            Skip.unless(judged, "device:loudspeaker-and-microphone", "whether an echo is cancelled takes a loudspeaker "
                    + "and a microphone: a person has to test it");
            LiveAudio.requireChangeable();
            var cable = LiveAudio.cable();
            // on Windows there is one cable: its microphone would hear the loudspeaker's voice as well
            Skip.when(Platform.current() == Platform.WINDOWS, "device:second-input", "Windows runners have one virtual input");
            var room = cable.second();
            var microphone = LiveAudio.heardOn(room);
            Skip.unlessDevice(microphone != null, "second-input", "no input of " + room.name());
            var frames = (NEAR + BOTH + 3) * RATE;
            var far = voice(210, 600, 1_700, frames);
            silence(far, 0, NEAR);
            var near = voice(125, 450, 1_200, frames);
            var before = SystemState.read();
            try {
                var plain = call(cable, room, microphone, far, near, false);
                var processed = call(cable, room, microphone, far, near, true);
                run.measure("plain", plain.toString());
                run.measure("plain-java-sound", String.format(Locale.ROOT, "near voice alone %.1f dB", plain.outside));
                run.measure("processed", processed.toString());
                if (plain.outside <= SILENT_DECIBELS) {
                    // an error of the check, no failure of the library
                    throw new IllegalStateException("BROKEN RIG: Java Sound does not hear the near voice at the microphone either: " + plain);
                }
                run.expect("off", plain.state == VoiceProcessingState.OFF, "without voice processing: " + plain);
                run.expect("state", processed.state != VoiceProcessingState.OFF && processed.steady,
                        "asked for, voice processing is off, or its state changes while nothing else does: " + processed);
                run.expect("heard", plain.near > SILENT_DECIBELS, "the microphone is silent, and Java Sound hears the voice: " + plain);
                // the answer to macOS's exact zeros: a canceller may silence an echo, never a voice
                run.expect("near-voice", processed.near > plain.near - NEAR_DECIBELS && processed.near < plain.near + NEAR_DECIBELS,
                        "the near voice does not come through: " + processed + "; without processing " + plain);
                run.expect("double-talk", processed.both > plain.both - 2 * NEAR_DECIBELS,
                        "the near voice is lost while both talk: " + processed + "; without processing " + plain);
            } finally {
                // a gain control that leaves the microphone at a third of its volume shows here
                SystemState.unchanged(run, before);
            }
        });
    }
}

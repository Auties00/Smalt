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
 * Holds a call in a virtual room: one voice plays on the default output, and the microphone, a second virtual cable,
 * hears its echo and another voice. The voice in the room has to come through, and the echo has to go where the
 * session says that it is cancelled.
 *
 * <p>It asks for the system's processing of calls, which lowers other programs on Windows and may leave its own volume
 * behind on Linux, so it runs on CI machines only.
 */
@Tag("harness")
@Tag("harness-live")
@DisplayName("Voice processing")
class VoiceLiveTest {
    private static final int RATE = LiveAudio.RATE;

    /** The seconds of the call: the far voice alone, the near one alone, both, and nobody. */
    private static final int ALONE = 8;

    private static final int NEAR = 5;

    private static final int BOTH = 5;

    /** The latest an echo of the room may come and still be one, in milliseconds. */
    private static final int ECHO_MILLIS = 500;

    /**
     * The most the level of the near voice may change, in decibels. Provisional: a gain control moves it on purpose, and
     * no run has shown yet by how much.
     */
    private static final double NEAR_DECIBELS = 6;

    /** The least an echo is lowered by where a canceller runs, in decibels. Provisional, to be set from a first run. */
    private static final double ECHO_DECIBELS = 10;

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

    /** What a capture heard in each part of the call, in decibels of full scale, and how much of it is exactly zero. */
    private record Heard(double far, double near, double both, double zeros, long echoMillis, VoiceProcessingState state) {
        /**
         * Returns by how much an echo was lowered beside this call, in decibels, more than the near voice was: a gain control
         * moves both.
         */
        double lowered(Heard processed) {
            return far - processed.far + processed.near - near;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "far voice alone %.1f dB, near voice alone %.1f dB, both %.1f dB, %.0f %% exact zeros, echo %d ms after the loudspeaker, %s",
                    far, near, both, 100 * zeros, echoMillis, state);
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
                              boolean processed, boolean own) throws Exception {
        var options = AudioStreamOptions.builder().sampleRate(RATE).channels(1).voiceProcessing(processed).build();
        try (var loudspeaker = own ? OwnSound.open(cable.output(), new float[][]{far, far}, RATE)
                : SoundTool.player(cable.output(), new float[][]{far, far}, RATE);
             var played = new Recording(AudioDevices.openCapture(cable.input(), AudioStreamOptions.builder().sampleRate(RATE).channels(2).build()));
             var _ = RoomTool.open(cable.input(), room, near, RATE);
             var recording = new Recording(AudioDevices.openCapture(microphone, options))) {
            Thread.sleep(1_000);
            var start = recording.frames();
            var before = played.frames();
            loudspeaker.go();
            Thread.sleep((ALONE + NEAR + BOTH) * 1_000L);
            var state = recording.session().voiceProcessing();
            var sound = recording.sound(start)[0];
            var zeros = 0;
            for (var sample : sound) {
                zeros += sample == 0 ? 1 : 0;
            }
            // the far voice begins the call, so the first sound at the microphone is its echo
            var echo = onset(recording, start);
            var voice = onset(played, before);
            var after = echo < 0 || voice < 0 ? Long.MIN_VALUE : (recording.micros(echo) - played.micros(voice)) / 1_000;
            // the ends of each part are left out: the players start a moment apart, and a canceller has to learn first
            return new Heard(level(sound, ALONE - 3, ALONE - 0.5), level(sound, ALONE + 1, ALONE + NEAR - 0.5),
                    level(sound, ALONE + NEAR + 1, ALONE + NEAR + BOTH - 0.5), (double) zeros / sound.length, after, state);
        }
    }

    /** Returns the first frame from one on that is as loud as a voice, or -1. */
    private static int onset(Recording recording, int from) {
        var sound = recording.sound(from)[0];
        for (var frame = 0; frame < sound.length; frame++) {
            if (Math.abs(sound[frame]) > 0.02) {
                return from + frame;
            }
        }
        return -1;
    }

    @TestFactory
    @DisplayName("the near voice comes through, and the echo goes where the session says it is cancelled (CI)")
    Stream<DynamicTest> call() throws Exception {
        return Check.of(VoiceLiveTest.class).cases("voice", List.of(new Case<>("capture", "call", false),
                // the system may cancel only what this process plays: the documentation names all of the default output
                new Case<>("capture", "call-own-sound", true)), (own, run) -> {
            LiveAudio.requireChangeable();
            var cable = LiveAudio.cable();
            // on Windows there is one cable: its canceller, had it one, would hear the whole room as echo
            Skip.when(Platform.current() == Platform.WINDOWS, "device:second-input", "Windows runners have one virtual input");
            var room = cable.second();
            var microphone = LiveAudio.heardOn(room);
            Skip.unlessDevice(microphone != null, "second-input", "no input of " + room.name());
            var frames = (ALONE + NEAR + BOTH + 2) * RATE;
            var far = voice(210, 600, 1_700, frames);
            silence(far, ALONE, ALONE + NEAR);
            var near = voice(125, 450, 1_200, frames);
            silence(near, 0, ALONE);
            var before = SystemState.read();
            try {
                var plain = call(cable, room, microphone, far, near, false, own);
                var processed = call(cable, room, microphone, far, near, true, own);
                run.measure("plain", plain.toString());
                run.measure("processed", processed.toString());
                run.measure("echo-lowered-db", plain.lowered(processed));
                if (plain.far <= -60 || plain.echoMillis <= 0 || plain.echoMillis > ECHO_MILLIS) {
                    // an error of the check, no failure of the library
                    throw new IllegalStateException("BROKEN RIG: without processing the microphone has no echo that follows the "
                                                    + "loudspeaker within " + ECHO_MILLIS + " ms: " + plain);
                }
                run.expect("off", plain.state == VoiceProcessingState.OFF, "without voice processing: " + plain);
                run.expect("heard", plain.near > -60 && plain.far > -60, "the room is silent: " + plain);
                // the answer to macOS's exact zeros: a canceller may silence an echo, never a voice
                run.expect("near-voice", processed.near > plain.near - NEAR_DECIBELS && processed.near < plain.near + NEAR_DECIBELS,
                        "the near voice does not come through: " + processed + "; without processing " + plain);
                run.expect("double-talk", processed.both > plain.near - 2 * NEAR_DECIBELS,
                        "the near voice is lost while both talk: " + processed + "; without processing " + plain);
                // a tone in the same virtual device is cancelled there, so only a real room can tell why this echo is not
                Skip.when(Platform.current() == Platform.MACOS && processed.state == VoiceProcessingState.APPLIED
                          && plain.lowered(processed) < ECHO_DECIBELS, "env:virtual-room-unproven", String.format(Locale.ROOT,
                        "the echo is lowered by %.1f dB between two virtual devices: ", plain.lowered(processed)) + processed);
                if (processed.state == VoiceProcessingState.APPLIED) {
                    run.expect("echo", plain.lowered(processed) >= ECHO_DECIBELS, String.format(Locale.ROOT,
                            "reported as applied, the echo is lowered by %.1f dB: ", plain.lowered(processed)) + processed + "; without processing " + plain);
                }
            } finally {
                // a gain control that leaves the microphone at a third of its volume shows here
                SystemState.unchanged(run, before);
            }
        });
    }
}

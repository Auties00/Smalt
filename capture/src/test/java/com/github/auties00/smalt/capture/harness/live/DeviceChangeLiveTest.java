package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter;
import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter.Verdict;
import com.github.auties00.smalt.capture.internal.Platform;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Changes the devices and the programs under a running session. Whatever happens, the session goes on with the right
 * sound within five seconds or ends with one failure; it never records silence without a word.
 *
 * <p>Programs that start, end and move their sound are tried on any machine with a virtual cable; what changes the
 * devices themselves only on a CI machine that allows it.
 */
@Tag("harness")
@Tag("harness-live")
@DisplayName("Device changes during a session")
class DeviceChangeLiveTest {
    /** The five seconds the README gives a headset to come back, its only limit for following a device. */
    private static final long LIMIT_MILLIS = 5_000;

    /** The aggregate device that comes and goes on macOS. */
    private static final String PLUG = "smalt-plug";

    private static final AudioStreamOptions STEREO = AudioStreamOptions.builder().sampleRate(LiveAudio.RATE).channels(2).build();

    private static ContinuityMeter meter(float[][] sound) {
        // after a change the sound may come through a conversion of the rate: here it only has to be there
        return new ContinuityMeter(sound, LiveAudio.RATE, 0.7, 3);
    }

    /** Returns whether the last second of a recording is the sound of a player, but for one break. */
    private static boolean hears(Recording recording, float[][] sound, CaseRun run, String name) {
        var frames = recording.sound(Math.max(0, recording.frames() - LiveAudio.RATE));
        var report = meter(sound).judge(frames);
        run.measure(name, report.toString());
        var right = report.count(Verdict.RIGHT) + report.count(Verdict.LEVEL);
        return right >= 95;
    }

    /** Waits until a recording has the sound, or failed. */
    private static void outcome(CaseRun run, Recording recording, float[][] sound, boolean quietIsRight) throws InterruptedException {
        Thread.sleep(LIMIT_MILLIS + 2_000);
        var heard = hears(recording, sound, run, "after");
        var failures = recording.failures();
        run.measure("failures", failures);
        var failedOnce = failures.size() == 1 && recording.ended();
        run.expect("goes-on-or-fails-once", failures.isEmpty() && !recording.ended() && (heard || quietIsRight) || failedOnce,
                (heard ? "the sound is there" : "silence, or something else") + ", failures " + failures + ", ended "
                + recording.ended());
    }

    @TestFactory
    @DisplayName("a process loopback follows its process to another output, and a child that starts late")
    Stream<DynamicTest> processes() throws Exception {
        return Check.of(DeviceChangeLiveTest.class).cases("process", List.of(new Case<>("process-loopback", "moves-output", "move"),
                new Case<>("process-loopback", "exclude-moves-output", "exclude-move"),
                new Case<>("process-loopback", "other-output", "elsewhere"),
                new Case<>("process-loopback", "starts-late", "late"),
                new Case<>("process-loopback", "ends", "end"), new Case<>("process-loopback", "is-killed", "kill")), (change, run) -> {
            var cable = LiveAudio.cable();
            var before = SystemState.read();
            LiveAudio.requireQuiet(before);
            var sound = LiveAudio.sound(501, 25);
            // the late child belongs to the tree of this process
            var target = change.equals("late") ? ProcessHandle.current() : null;
            var first = change.equals("elsewhere") ? cable.second() : cable.output();
            // a program that plays nothing, for the mode that leaves one out: the player belongs to this process's tree
            try (var idle = cable.recorder(); var player = SoundTool.player(first, sound, LiveAudio.RATE);
                 var recording = new Recording(change.equals("exclude-move")
                         ? AudioDevices.openProcessLoopback(idle.handle(), ProcessLoopbackMode.EXCLUDE_TREE, STEREO)
                         : AudioDevices.openProcessLoopback(target == null ? player.handle() : target,
                         ProcessLoopbackMode.INCLUDE_TREE, STEREO))) {
                if (change.equals("late")) {
                    Thread.sleep(2_000);
                    try (var late = cable.player(sound)) {
                        late.go();
                        outcome(run, recording, sound, false);
                    }
                    return;
                }
                player.go();
                Thread.sleep(3_000);
                run.expect("before", hears(recording, sound, run, "before"), "the process is not heard before the change");
                switch (change) {
                    case "move", "exclude-move" -> player.move(cable.second());
                    case "end" -> player.close();
                    case "kill" -> player.kill();
                    default -> {
                        // it plays where it did
                    }
                }
                var ends = change.equals("end") || change.equals("kill");
                Thread.sleep(LIMIT_MILLIS / 2);
                // Java Sound may fail to play on the other output, which says nothing of the library
                Skip.unless(ends || SystemState.plays(player.handle().pid()), "env:player-silent",
                        "the system does not hear the player either");
                outcome(run, recording, sound, ends);
            } finally {
                SystemState.unchanged(run, before);
            }
        });
    }

    private record Change(String kind, String verb) {
    }

    @TestFactory
    @DisplayName("a session goes on or fails once when its device, the default or the service changes (CI)")
    Stream<DynamicTest> devices() throws Exception {
        var cases = new ArrayList<Case<Change>>();
        for (var kind : List.of("capture", "loopback", "process-loopback", "playback")) {
            for (var verb : List.of("default", "disable", "rate", "restart")) {
                cases.add(new Case<>(kind, verb, new Change(kind, verb)));
            }
        }
        return Check.of(DeviceChangeLiveTest.class).cases("device", cases, (change, run) -> {
            LiveAudio.requireChangeable();
            var cable = change.verb.equals("disable") ? removable() : LiveAudio.cable();
            var other = change.verb.equals("default") ? cable.second() : null;
            var sound = LiveAudio.sound(601, 25);
            var next = LiveAudio.sound(602, 25);
            try (var player = cable.player(sound)) {
                if (change.kind.equals("playback")) {
                    playback(run, cable, change, other);
                    return;
                }
                try (var recording = new Recording(open(change.kind, cable, player))) {
                    player.go();
                    Thread.sleep(3_000);
                    run.expect("before", hears(recording, sound, run, "before"), "nothing is heard before the change");
                    apply(change.verb, cable, other);
                    if (change.verb.equals("default") || change.kind.equals("process-loopback")) {
                        // the player goes on where it plays, or a program of the machine follows the change by itself
                        outcome(run, recording, sound, change.verb.equals("disable"));
                    } else if (change.verb.equals("disable")) {
                        outcome(run, recording, sound, false);
                    } else {
                        // the change ended the player's own stream too
                        try (var again = cable.player(next)) {
                            again.go();
                            outcome(run, recording, next, false);
                        }
                    }
                }
            } finally {
                restore(change.verb, cable);
            }
        });
    }

    /** Returns a cable that can be taken away: on macOS, whose drivers cannot, an aggregate device over the second one. */
    private static LiveAudio removable() throws Exception {
        if (Platform.current() != Platform.MACOS) {
            return LiveAudio.cable();
        }
        change("enable", PLUG, "0");
        Thread.sleep(2_000);
        return new LiveAudio(AudioDevices.outputs().stream().filter(output -> output.name().equals(PLUG)).findFirst().orElseThrow(),
                AudioDevices.inputs().stream().filter(input -> input.name().equals(PLUG)).findFirst().orElseThrow());
    }

    private static AudioCaptureSession open(String kind, LiveAudio cable, SoundTool player) throws CaptureException, InterruptedException {
        return switch (kind) {
            case "capture" -> AudioDevices.openCapture(cable.input(), STEREO);
            case "loopback" -> AudioDevices.openLoopback(cable.output(), STEREO);
            default -> AudioDevices.openProcessLoopback(player.handle(), ProcessLoopbackMode.INCLUDE_TREE, STEREO);
        };
    }

    /** Plays with Smalt through the change: the sound comes out of the cable again, or one write fails. */
    private static void playback(CaseRun run, LiveAudio cable, Change change, AudioDevice.Output other) throws Exception {
        var sound = LiveAudio.sound(603, 40);
        var failures = new ArrayList<String>();
        try (var session = AudioDevices.openPlayback(cable.output(), STEREO)) {
            var writer = Thread.ofPlatform().daemon().start(() -> write(session, sound, failures));
            Thread.sleep(2_000);
            apply(change.verb, cable, other);
            Thread.sleep(LIMIT_MILLIS);
            var heard = false;
            if (!change.verb.equals("disable")) {
                try (var recorder = cable.recorder()) {
                    recorder.go();
                    Thread.sleep(2_000);
                    var report = meter(sound).judge(recorder.recorded());
                    run.measure("after", report.toString());
                    heard = report.count(Verdict.RIGHT) + report.count(Verdict.LEVEL) >= 50;
                }
            }
            synchronized (failures) {
                run.measure("failures", List.copyOf(failures));
                run.expect("goes-on-or-fails-once", failures.isEmpty() ? heard : failures.size() == 1,
                        "heard: " + heard + ", failures " + failures);
            }
            session.close();
            writer.join(5_000);
        }
    }

    private static void write(AudioPlaybackSession session, float[][] sound, List<String> failures) {
        var part = new float[960];
        for (var at = 0; at + 480 <= sound[0].length; at += 480) {
            for (var frame = 0; frame < 480; frame++) {
                part[2 * frame] = sound[0][at + frame];
                part[2 * frame + 1] = sound[1][at + frame];
            }
            try {
                if (session.write(part, 0, 480) < 480) {
                    return;
                }
            } catch (CaptureException failure) {
                synchronized (failures) {
                    failures.add(failure.toString());
                }
            } catch (InterruptedException stopped) {
                return;
            }
        }
    }

    private static void apply(String verb, LiveAudio cable, AudioDevice.Output other) throws IOException, InterruptedException {
        change(verb, name(verb.equals("default") ? other : cable.output()), verb.equals("rate") ? "44100" : "0");
    }

    /** Puts the devices back as the job provisioned them. */
    private static void restore(String verb, LiveAudio cable) throws IOException, InterruptedException {
        switch (verb) {
            case "default" -> change("default", name(cable.output()), "0");
            // the aggregate device of macOS is not put back
            case "disable" -> change(Platform.current() == Platform.MACOS ? "disable" : "enable", name(cable.output()), "0");
            case "rate" -> change("rate", name(cable.output()), "48000");
            default -> {
                // the service is back by itself
            }
        }
        Thread.sleep(2_000);
    }

    private static String name(AudioDevice device) {
        return Platform.current() == Platform.LINUX ? device.id().startsWith("pulse:") ? device.id().substring(6) : "smalt" : device.name();
    }

    private static void change(String verb, String name, String rate) throws IOException, InterruptedException {
        switch (Platform.current()) {
            case WINDOWS -> SystemState.run("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                    SystemState.script("change-windows.ps1").toString(), verb, name.replaceAll(" \\(.*", ""), rate);
            case MACOS -> SystemState.run("bash", SystemState.script("change-macos.sh").toString(), verb, name, rate);
            default -> SystemState.run("bash", SystemState.script("change-linux.sh").toString(), verb, name, rate);
        }
    }
}

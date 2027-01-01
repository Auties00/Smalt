package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioPlaybackSession;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter;
import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter.Report;
import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter.Verdict;
import com.github.auties00.smalt.capture.harness.meter.Noise;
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
import java.util.concurrent.atomic.AtomicLong;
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

    private static int right(Report report) {
        return report.count(Verdict.RIGHT) + report.count(Verdict.LEVEL);
    }

    /**
     * Judges a second of sound that may have been converted to another rate and back on its way, which puts it between
     * the frames of the one played and takes its highest tones.
     */
    private static Report judge(float[][] sound, float[][] frames, CaseRun run, String name) {
        var report = meter(sound).judge(frames);
        run.measure(name, report.toString());
        if (right(report) >= 95 || frames[0].length < LiveAudio.RATE / 2) {
            return report;
        }
        var filtered = Noise.lowPass(frames, 0.3);
        var converted = meter(Noise.lowPass(sound, 0.3)).aligned(filtered).judge(filtered);
        run.measure(name + "-converted", converted.toString());
        return right(converted) > right(report) ? converted : report;
    }

    /**
     * Returns whether a recording has the sound of a player now, but for one break: in the frames that come from here
     * on, so that a session which delivers nothing any more is not judged by what it had before.
     */
    private static boolean hears(Recording recording, float[][] sound, CaseRun run, String name) throws InterruptedException {
        var from = recording.frames();
        Thread.sleep(1_500);
        var gained = recording.frames() - from;
        run.measure(name + "-frames", gained);
        recording.trace(run, name + "-tap");
        return right(judge(sound, recording.sound(Math.max(from, recording.frames() - LiveAudio.RATE)), run, name)) >= 95;
    }

    /** Waits until a recording has the sound, or failed. */
    private static void outcome(CaseRun run, Recording recording, float[][] sound, boolean quietIsRight) throws InterruptedException {
        Thread.sleep(LIMIT_MILLIS + 1_000);
        var heard = hears(recording, sound, run, "after");
        var failures = recording.failures();
        run.measure("failures", failures);
        var failedOnce = failures.size() == 1 && recording.ended();
        run.expect("goes-on-or-fails-once", failures.isEmpty() && !recording.ended() && (heard || quietIsRight) || failedOnce,
                (heard ? "the sound is there" : "nothing, silence, or something else") + ", failures " + failures + ", ended "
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
            var sound = LiveAudio.sound(501, 35);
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
                Skip.unless(ends || SystemState.plays(player.handle().pid()) && heardOutside(run, change.contains("move")
                        || change.equals("elsewhere") ? cable.second() : cable.output(), sound), "env:player-silent",
                        "the system does not hear the player either");
                outcome(run, recording, sound, ends);
            } finally {
                SystemState.unchanged(run, before);
            }
        });
    }

    /** Returns whether a recorder of Java Sound hears the player on the output it plays on, where that has an input. */
    private static boolean heardOutside(CaseRun run, AudioDevice.Output output, float[][] sound) throws Exception {
        var input = LiveAudio.heardOn(output);
        if (input == null) {
            return true;
        }
        try (var recorder = SoundTool.recorder(input, LiveAudio.RATE)) {
            recorder.go();
            Thread.sleep(1_500);
            return right(judge(sound, recorder.recorded(), run, "java-sound")) >= 50;
        }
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
            // on Windows the cable has two devices, each with a rate and a switch of its own
            var changed = change.verb.equals("default") ? cable.second()
                    : change.kind.equals("capture") && Platform.current() == Platform.WINDOWS ? cable.input() : cable.output();
            var sound = LiveAudio.sound(601, 50);
            var next = LiveAudio.sound(602, 25);
            try (var player = cable.player(sound)) {
                if (change.kind.equals("playback")) {
                    playback(run, cable, change, changed);
                    return;
                }
                AudioCaptureSession session;
                try {
                    // the service ends every player, so there the loopback records the programs of this process, a new one too
                    session = open(change.kind, cable, change.verb.equals("restart") ? ProcessHandle.current() : player.handle());
                } catch (CaptureException refused) {
                    run.measure("opens-later", opensLater(change.kind, cable, player));
                    run.expect("opens", false, "the session does not open: " + refused);
                    return;
                }
                try (var recording = new Recording(session)) {
                    player.go();
                    Thread.sleep(3_000);
                    run.expect("before", hears(recording, sound, run, "before"), "nothing is heard before the change");
                    apply(change.verb, changed);
                    if (change.verb.equals("default") && !change.kind.equals("process-loopback")) {
                        if (Platform.current() == Platform.LINUX) {
                            // PulseAudio takes the streams of the old default sink along, even those that asked for it
                            player.move(cable.output());
                        }
                        Skip.unless(heardOutside(run, cable.output(), sound), "env:player-silent",
                                "the second recorder does not hear the player there either");
                    }
                    if (change.verb.equals("default") || change.kind.equals("process-loopback") && !change.verb.equals("restart")) {
                        // the player goes on where it plays, or a program of the machine follows the change by itself
                        outcome(run, recording, sound, change.verb.equals("disable"));
                    } else if (change.verb.equals("disable")) {
                        outcome(run, recording, sound, false);
                    } else {
                        // the change ended the player's own stream too, or it would play into the next one's sound
                        player.close();
                        try (var again = cable.player(next)) {
                            again.go();
                            if (change.kind.equals("process-loopback")) {
                                // a session opened now tells a player that is silent from an old session that hears nothing
                                try (var fresh = new Recording(open(change.kind, cable, ProcessHandle.current()))) {
                                    Thread.sleep(1_000);
                                    Skip.unless(hears(fresh, next, run, "fresh"), "env:player-silent",
                                            "a session opened after the restart does not hear the new player either");
                                }
                            }
                            outcome(run, recording, next, false);
                        }
                    }
                }
            } finally {
                restore(change.verb, cable, changed);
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

    /** Tells a refusal that passes by itself from one that stays: what further attempts bring, a fifth of a second apart. */
    private static List<String> opensLater(String kind, LiveAudio cable, SoundTool player) throws InterruptedException {
        var attempts = new ArrayList<String>();
        for (var attempt = 0; attempt < 10 && !attempts.contains("opened"); attempt++) {
            Thread.sleep(200);
            try (var _ = open(kind, cable, player.handle())) {
                attempts.add("opened");
            } catch (CaptureException refused) {
                attempts.add(refused.getMessage());
            }
        }
        return attempts;
    }

    private static AudioCaptureSession open(String kind, LiveAudio cable, ProcessHandle player) throws CaptureException, InterruptedException {
        return switch (kind) {
            case "capture" -> AudioDevices.openCapture(cable.input(), STEREO);
            case "loopback" -> AudioDevices.openLoopback(cable.output(), STEREO);
            default -> AudioDevices.openProcessLoopback(player, ProcessLoopbackMode.INCLUDE_TREE, STEREO);
        };
    }

    /** Plays with Smalt through the change: the sound comes out of the cable again, or one write fails. */
    private static void playback(CaseRun run, LiveAudio cable, Change change, AudioDevice changed) throws Exception {
        var sound = LiveAudio.sound(603, 60);
        var failures = new ArrayList<String>();
        try (var session = AudioDevices.openPlayback(cable.output(), STEREO)) {
            var writer = Thread.ofPlatform().daemon().start(() -> write(session, sound, failures));
            Thread.sleep(2_000);
            apply(change.verb, changed);
            // the two seconds that a recording has too beyond the limit
            Thread.sleep(LIMIT_MILLIS + 2_000);
            // the server of Linux moves a stream whose output went away to the other one
            var input = !change.verb.equals("disable") ? cable.input()
                    : Platform.current() == Platform.LINUX ? LiveAudio.heardOn(cable.second()) : null;
            var written = WRITTEN.get();
            var heard = input != null && recorded(run, input, sound, "after");
            run.measure("written-meanwhile", WRITTEN.get() - written);
            List<String> failed;
            synchronized (failures) {
                failed = List.copyOf(failures);
            }
            run.measure("failures", failed);
            session.close();
            writer.join(5_000);
            if (input != null && !heard && failed.isEmpty()) {
                // the same recorder has to hear Java Sound's player there, or it says nothing
                var control = LiveAudio.sound(604, 5);
                try (var player = SoundTool.player(change.verb.equals("disable") ? cable.second() : cable.output(), control, LiveAudio.RATE)) {
                    player.go();
                    Skip.unless(recorded(run, input, control, "control"), "env:recorder-deaf", "the recorder does not hear Java Sound either");
                }
            }
            run.expect("goes-on-or-fails-once", failed.isEmpty() ? heard : failed.size() == 1,
                    "heard: " + heard + ", failures " + failed);
        }
    }

    /** Records two seconds with Java Sound and returns whether half a second of them is the sound. */
    private static boolean recorded(CaseRun run, AudioDevice.Input input, float[][] sound, String name) throws Exception {
        try (var recorder = SoundTool.recorder(input, LiveAudio.RATE)) {
            recorder.go();
            Thread.sleep(2_000);
            return right(judge(sound, recorder.recorded(), run, name)) >= 50;
        }
    }

    /** The frames written to the playback of the running case. */
    private static final AtomicLong WRITTEN = new AtomicLong();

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
                WRITTEN.addAndGet(480);
            } catch (CaptureException failure) {
                synchronized (failures) {
                    failures.add(failure.toString());
                }
            } catch (InterruptedException stopped) {
                return;
            }
        }
    }

    private static void apply(String verb, AudioDevice changed) throws IOException, InterruptedException {
        try {
            change(verb, name(changed), verb.equals("rate") ? "44100" : "0");
        } catch (IllegalStateException failure) {
            Skip.when(failure.getMessage().contains("STILL ACTIVE"), "env:not-disabled", "Windows still lists the device as active");
            throw failure;
        }
    }

    /** Puts the devices back as the job provisioned them. */
    private static void restore(String verb, LiveAudio cable, AudioDevice changed) throws IOException, InterruptedException {
        switch (verb) {
            case "default" -> change("default", name(cable.output()), "0");
            // the aggregate device of macOS is not put back
            case "disable" -> change(Platform.current() == Platform.MACOS ? "disable" : "enable", name(changed), "0");
            case "rate" -> change("rate", name(changed), "48000");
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

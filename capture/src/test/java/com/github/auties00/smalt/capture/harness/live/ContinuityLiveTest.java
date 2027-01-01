package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.capture.audio.AudioCaptureSession;
import com.github.auties00.smalt.capture.audio.AudioDevice;
import com.github.auties00.smalt.capture.audio.AudioDevices;
import com.github.auties00.smalt.capture.audio.AudioShareMode;
import com.github.auties00.smalt.capture.audio.AudioStreamOptions;
import com.github.auties00.smalt.capture.audio.ProcessLoopbackMode;
import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter;
import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter.Break;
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

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

/**
 * Plays a known sound through a virtual cable with a program that is not Smalt, records it with every kind of session,
 * and judges each ten milliseconds of the recording; and the other way round for a playback.
 */
@Tag("harness")
@Tag("harness-live")
@DisplayName("Continuity of recorded and played sound")
class ContinuityLiveTest {
    /** The seconds judged. */
    private static final int SECONDS = 6;

    /**
     * How well ten milliseconds match the ones played: the paths are digital and round to 16 bits at worst, which leaves
     * the noise 60 dB below the sound; this allows it at 37.
     */
    private static final double MATCH = 0.9999;

    /** The same for a path that converts the rate, whose filters need not be the reference's: noise at 17 dB. */
    private static final double CONVERTED_MATCH = 0.99;

    /** How far a level may be off: half a decibel is the least a listener notices. */
    private static final double DECIBELS = 0.5;

    /** The same for a path that converts nothing, where a level has no reason to change: the rounding to 16 bits. */
    private static final double EXACT_DECIBELS = 0.05;

    /**
     * The longest wait of a thread that a machine fit for the test shows, in milliseconds: the 40 ms that Smalt's
     * default options have the device hold.
     */
    private static final long STARVED_MILLIS = 40;

    /** The runs of a case, of which only starved ones are followed by another. */
    private static final int RUNS = 3;

    /** A way to open a session that hears what the player plays; the other process plays nothing. */
    private interface Opening {
        AudioCaptureSession open(LiveAudio cable, ProcessHandle player, ProcessHandle other)
                throws CaptureException, InterruptedException;
    }

    /**
     * A path of recorded sound.
     *
     * @param seed the seed of its sounds, less the number of the run: a device may still hold the end of the last case's
     * @param own whether this process plays the sound and is the second recorder too
     */
    private record Path(int seed, Opening opening, int rate, int channels, boolean exclusive, boolean own) {
        Path(int seed, Opening opening, int rate, int channels) {
            this(seed, opening, rate, channels, false, false);
        }
    }

    private static AudioStreamOptions.Builder options() {
        return AudioStreamOptions.builder().sampleRate(LiveAudio.RATE).channels(2);
    }

    private static List<Case<Path>> paths() {
        // no other process gets at a device that macOS lends to this one alone
        var alone = Platform.current() == Platform.MACOS;
        return List.of(
                new Case<>("input", "shared", new Path(100, (cable, _, _) -> AudioDevices.openCapture(cable.input(), options().build()),
                        LiveAudio.RATE, 2)),
                new Case<>("input", "voice-format", new Path(110, (cable, _, _) -> AudioDevices.openCapture(cable.input(),
                        AudioStreamOptions.builder().sampleRate(16_000).channels(1).build()), 16_000, 1)),
                new Case<>("input", "exclusive", new Path(120, (cable, _, _) -> AudioDevices.openCapture(cable.input(),
                        options().shareMode(AudioShareMode.EXCLUSIVE).build()), LiveAudio.RATE, 2, true, alone)),
                new Case<>("input", "own-sound", new Path(160, (cable, _, _) -> AudioDevices.openCapture(cable.input(), options().build()),
                        LiveAudio.RATE, 2, false, true)),
                new Case<>("loopback", "device", new Path(130, (cable, _, _) -> AudioDevices.openLoopback(cable.output(),
                        options().build()), LiveAudio.RATE, 2)),
                new Case<>("process-loopback", "include", new Path(140, (_, player, _) -> AudioDevices.openProcessLoopback(player,
                        ProcessLoopbackMode.INCLUDE_TREE, options().build()), LiveAudio.RATE, 2)),
                new Case<>("process-loopback", "exclude", new Path(150, (_, _, other) -> AudioDevices.openProcessLoopback(
                        other, ProcessLoopbackMode.EXCLUDE_TREE, options().build()), LiveAudio.RATE, 2)));
    }

    @TestFactory
    @DisplayName("every ten milliseconds recorded are the ones played")
    Stream<DynamicTest> recordings() throws Exception {
        return Check.of(ContinuityLiveTest.class).cases("record", paths(), (path, run) -> {
            var cable = LiveAudio.cable();
            var before = SystemState.read();
            LiveAudio.requireQuiet(before);
            if (refused(run, cable.input(), path.exclusive, () -> path.opening.open(cable, ProcessHandle.current(), ProcessHandle.current()))) {
                return;
            }
            try {
                repeated(run, attempt -> record(cable, path, run, attempt));
            } finally {
                SystemState.unchanged(run, before);
            }
        });
    }

    /** One run of a case, which returns what states its rules, or null when the machine was too busy to tell. */
    private interface Attempt {
        Runnable run(int attempt) throws Exception;
    }

    /** Runs a case again only when the machine was measurably starved, or the cable broke the sound, and says so. */
    private static void repeated(CaseRun run, Attempt attempt) throws Exception {
        for (var index = 1; index <= RUNS; index++) {
            var rules = attempt.run(index);
            if (rules != null) {
                run.measure("runs", index);
                rules.run();
                return;
            }
        }
        throw Skip.now("env:starved", "this machine held threads for longer than the device's buffer, or the cable lost sound, in each of "
                                           + RUNS + " runs");
    }

    /** An opening that has to be refused. */
    private interface Refused {
        AutoCloseable open() throws CaptureException, InterruptedException;
    }

    /** Holds a device of a sound server of Linux to its documented refusal of the exclusive mode; others have one. */
    private static boolean refused(CaseRun run, AudioDevice device, boolean exclusive, Refused opening) throws Exception {
        if (!exclusive || !device.id().startsWith("pulse:")) {
            return false;
        }
        try (var _ = opening.open()) {
            run.expect("refused", false, "a sound server has no exclusive mode, and the session opens");
        } catch (CaptureException refusal) {
            run.expect("refused", refusal instanceof CaptureException.Unsupported, "another failure: " + refusal);
        }
        return true;
    }

    private static Runnable record(LiveAudio cable, Path path, CaseRun run, int attempt) throws Exception {
        var seed = path.seed + attempt;
        var sound = LiveAudio.sound(seed, SECONDS + 5);
        try (var player = path.own ? OwnSound.open(cable.output(), sound, LiveAudio.RATE) : cable.player(sound);
             var second = path.own ? OwnSound.open(cable.input(), null, LiveAudio.RATE) : cable.recorder(); var starvation = new Starvation();
             var recording = new Recording(path.opening.open(cable, player.handle(), second.handle()))) {
            second.go();
            player.go();
            // the output of a busy server was seen to begin two seconds after its player
            Thread.sleep(SECONDS * 1_000 + 2_000);
            var overruns = recording.session().overruns();
            var heard = recording.sound(0);
            var idle = recording.idleMillis();
            var reference = second.recorded();
            var delay = starvation.millis();
            recording.trace(run, "tap" + suffix(attempt));
            var own = path.rate == LiveAudio.RATE ? meter(sound).judge(heard) : resampled(sound, path.rate, heard);
            if (path.channels == 1 && own.count(Verdict.DAMAGED) > 0) {
                // tells a recording of one channel from a damaged one
                for (var channel = 0; channel < 2; channel++) {
                    run.measure("as-channel-" + channel + suffix(attempt), resampled(new float[][]{sound[channel], sound[channel]},
                            path.rate, heard).toString());
                }
            }
            var other = meter(sound).judge(reference);
            var losses = own.breaks().stream().filter(gap -> !shared(gap, other, path.rate)).toList();
            run.measure("seed", LiveAudio.SEED);
            run.measure("smalt" + suffix(attempt), own.toString());
            run.measure("java-sound" + suffix(attempt), other.toString());
            run.measure("longest-wait-ms" + suffix(attempt), delay);
            run.measure("overruns" + suffix(attempt), overruns);
            if (delay > STARVED_MILLIS && !own.breaks().isEmpty()) {
                // a busy machine may lose sound, but the session has to tell
                var untold = losses.stream().filter(gap -> !told(gap, recording, path.rate)).toList();
                run.expect("loss-told", untold.isEmpty(), "lost or repeated without a word: " + untold);
                return null;
            }
            if (path.rate != LiveAudio.RATE && !other.breaks().isEmpty()) {
                // the cable itself lost or repeated sound, which moves the rest between the frames of the lower rate
                run.measure("cable-broke" + suffix(attempt), other.breaks().size());
                return null;
            }
            if (own.count(Verdict.DAMAGED) > 0) {
                // somebody may have begun to play meanwhile
                LiveAudio.requireQuiet(SystemState.read());
            }
            return () -> {
                run.expect("no-failure", recording.failures().isEmpty(), recording.failures().toString());
                whole(run, own, path.rate);
                // the session ran before the player, so it has the sound from its first block on, as the cable had it
                var late = Math.max(0, other.first() < 0 ? 0 : (other.first() + other.lag()) * path.rate / LiveAudio.RATE);
                run.expect("from-start", own.first() >= 0 && own.first() + own.lag() <= late + 2 * path.rate / 100,
                        "the start of the sound is missing: frame " + (own.first() + own.lag()) + " came first");
                var heardLast = other.last() < 0 ? -1 : other.last() + other.lag();
                run.expect("to-end", toEnd(own.last() + own.lag(), path.rate, heardLast) && idle <= 200,
                        "the sound ends at its frame " + (own.last() + own.lag()) + " of " + path.rate + " Hz, the second recorder's at "
                                + heardLast + " of " + LiveAudio.RATE + ", and the last read was " + idle + " ms ago");
                run.expect("no-loss", losses.isEmpty(), "lost or repeated by the session alone, on a machine that kept up: " + losses);
            };
        }
    }

    /**
     * Returns whether a recording has the sound to its end: the seconds judged, or, where the player began late, as much as
     * the second recorder heard. That one is asked a moment later, and each has up to a tenth of a second under way.
     *
     * @param end the frame after the last one heard
     * @param rate the rate of the recording
     * @param other the same of the second recorder, at {@link LiveAudio#RATE}, or -1 if it heard nothing
     */
    static boolean toEnd(long end, int rate, long other) {
        var whole = (long) SECONDS * rate;
        return end >= (other < 0 ? whole : Math.min(whole, other * rate / LiveAudio.RATE - rate / 4));
    }

    private static String suffix(int attempt) {
        return attempt == 1 ? "" : "." + attempt;
    }

    private static ContinuityMeter meter(float[][] sound) {
        return new ContinuityMeter(sound, LiveAudio.RATE, MATCH, EXACT_DECIBELS);
    }

    /** Judges a mono recording at another rate: the system mixes the channels and filters before it converts. */
    private static Report resampled(float[][] sound, int rate, float[][] recording) {
        var mixed = new float[2][sound[0].length];
        for (var frame = 0; frame < mixed[0].length; frame++) {
            mixed[0][frame] = (sound[0][frame] + sound[1][frame]) / 2;
            // the second channel stays its own, so that a recording of one channel only is told apart
            mixed[1][frame] = sound[1][frame];
        }
        // both are cut well below half of the lower rate, near which the filters of two resamplers differ
        var reference = Noise.lowPass(Noise.resample(Noise.lowPass(mixed, 0.45 * rate / LiveAudio.RATE), LiveAudio.RATE, rate), 0.3);
        var filtered = Noise.lowPass(recording, 0.3);
        return new ContinuityMeter(reference, rate, CONVERTED_MATCH, DECIBELS).aligned(filtered).judge(filtered);
    }

    private static void whole(CaseRun run, Report report, int rate) {
        // a second for the start of the devices
        run.expect("heard", report.first() >= 0 && report.last() - report.first() >= (SECONDS - 1) * rate - rate / 2,
                "the sound is not in the recording: " + report);
        run.expect("level", report.count(Verdict.LEVEL) == 0, "another level: " + report);
        run.expect("channels", report.count(Verdict.SWAPPED) == 0, "channels exchanged: " + report);
        run.expect("clean", report.count(Verdict.DAMAGED) == 0, "other sound in the recording, or a wrong channel: " + report);
    }

    /** Returns whether the second recorder has a break at the same place: then the player or the cable made it. */
    private static boolean shared(Break gap, Report other, int rate) {
        var position = gap.position() * LiveAudio.RATE / rate;
        // the start of a device's stream may lag, so a place is the same within two blocks
        return other.breaks().stream().anyMatch(found -> Math.abs(found.position() - position) <= LiveAudio.RATE / 50);
    }

    /** Returns whether the session tells of a loss: by its overruns, or by stamps that leave the time out. */
    private static boolean told(Break gap, Recording recording, int rate) {
        var reported = recording.reported(gap.at());
        // the stamps of two reads were seen to jitter by a millisecond against each other: they tell no smaller loss
        var jitter = rate / 500;
        return gap.lost() > 0 && (reported[0] >= gap.lost()
                                  || gap.lost() > jitter && Math.abs(reported[1] - gap.lost()) <= jitter);
    }

    @TestFactory
    @DisplayName("of two processes that play, the one asked for is heard, whole, and the other is not")
    Stream<DynamicTest> leftOut() throws Exception {
        return Check.of(ContinuityLiveTest.class).cases("leave-out", List.of(
                new Case<>("process-loopback", "exclude-other", ProcessLoopbackMode.EXCLUDE_TREE),
                new Case<>("process-loopback", "include-one", ProcessLoopbackMode.INCLUDE_TREE)), (mode, run) -> {
                    var cable = LiveAudio.cable();
                    var before = SystemState.read();
                    LiveAudio.requireQuiet(before);
                    var heard = LiveAudio.sound(201, SECONDS + 5);
                    var hidden = LiveAudio.sound(202, SECONDS + 5);
                    try (var player = cable.player(heard); var other = cable.player(hidden)) {
                        repeated(run, attempt -> {
                            try (var second = cable.recorder(); var starvation = new Starvation(); var recording = new Recording(AudioDevices
                                    .openProcessLoopback((mode == ProcessLoopbackMode.EXCLUDE_TREE ? other : player).handle(), mode,
                                            options().build()))) {
                                second.go();
                                if (attempt == 1) {
                                    player.go();
                                    other.go();
                                }
                                Thread.sleep(3_000);
                                var own = recording.sound(0);
                                var mixed = second.recorded();
                                recording.trace(run, "tap" + suffix(attempt));
                                var report = meter(heard).judge(own);
                                // the second recorder hears both, each at 0.7 of the whole, and so tells how much there was
                                var both = new ContinuityMeter(heard, LiveAudio.RATE, 0.6, 6).judge(mixed);
                                run.measure("smalt" + suffix(attempt), report.toString());
                                run.measure("java-sound" + suffix(attempt), both.toString());
                                if (starvation.millis() > STARVED_MILLIS && !report.breaks().isEmpty()) {
                                    return null;
                                }
                                // a piece missing from a block damages it as another sound does, but holds nothing of the other
                                var damaged = report.count(Verdict.DAMAGED);
                                var leaked = damaged > 0 && meter(hidden).isIn(own);
                                if (damaged > 0 && !leaked && attempt < RUNS) {
                                    run.measure("broken" + suffix(attempt), "by the session or by the system");
                                    return null;
                                }
                                var there = both.count(Verdict.RIGHT) + both.count(Verdict.LEVEL);
                                Skip.unless(there >= 100, "env:player-silent", "the second recorder does not hear the player either");
                                return () -> {
                                    // three seconds less a slow start, which the second recorder shows, and a tenth of one's own
                                    run.expect("heard", report.count(Verdict.RIGHT) >= Math.min(200, there - 10),
                                            "the other process is not heard: " + report + "; the second recorder has " + there);
                                    // the sound left out would be as loud as the one heard, and damage every block
                                    run.expect("left-out", !leaked, "the process left out is heard: " + report);
                                    run.expect("whole", damaged == 0 || leaked, "pieces are missing, in " + RUNS + " of " + RUNS
                                            + " runs: " + report);
                                };
                            }
                        });
                    } finally {
                        SystemState.unchanged(run, before);
                    }
                });
    }

    @TestFactory
    @DisplayName("every ten milliseconds written to a playback come out of the cable")
    Stream<DynamicTest> playbacks() throws Exception {
        return Check.of(ContinuityLiveTest.class).cases("play", List.of(
                new Case<>("output", "shared", options().build()),
                new Case<>("output", "exclusive", options().shareMode(AudioShareMode.EXCLUSIVE).build())), (options, run) -> {
            var cable = LiveAudio.cable();
            var before = SystemState.read();
            LiveAudio.requireQuiet(before);
            if (refused(run, cable.output(), options.shareMode() == AudioShareMode.EXCLUSIVE, () -> AudioDevices.openPlayback(cable.output(), options))) {
                return;
            }
            try {
                repeated(run, attempt -> play(cable, options, run, attempt));
            } finally {
                SystemState.unchanged(run, before);
            }
        });
    }

    /**
     * Plays with Smalt and records with two recorders: a break only one of them has is that recorder's. One in both may
     * still be the cable's, which breaks the sound now and then: in shared mode a loopback of the output, taken before the
     * cable, tells; in exclusive mode nothing can, and only breaks in every run count.
     */
    private static Runnable play(LiveAudio cable, AudioStreamOptions options, CaseRun run, int attempt) throws Exception {
        var sound = LiveAudio.sound((options.shareMode() == AudioShareMode.SHARED ? 300 : 310) + attempt, SECONDS);
        var samples = new float[2 * sound[0].length];
        for (var frame = 0; frame < sound[0].length; frame++) {
            samples[2 * frame] = sound[0][frame];
            samples[2 * frame + 1] = sound[1][frame];
        }
        // no other process gets at a device that macOS lends to this one alone
        var alone = options.shareMode() == AudioShareMode.EXCLUSIVE && Platform.current() == Platform.MACOS;
        try (var first = alone ? OwnSound.open(cable.input(), null, LiveAudio.RATE) : cable.recorder();
             var second = alone ? OwnSound.open(cable.input(), null, LiveAudio.RATE) : cable.recorder(); var starvation = new Starvation();
             var before = options.shareMode() == AudioShareMode.SHARED
                     ? new Recording(AudioDevices.openLoopback(cable.output(), options().build())) : null;
             var session = AudioDevices.openPlayback(cable.output(), options)) {
            first.go();
            second.go();
            Thread.sleep(300);
            var idle = session.underruns();
            session.write(samples, 0, sound[0].length);
            // silence before the first write and after the last one is no loss
            var underruns = session.underruns() - idle;
            session.drain();
            Thread.sleep(300);
            var reports = List.of(meter(sound).judge(first.recorded()), meter(sound).judge(second.recorded()));
            run.measure("java-sound" + suffix(attempt), reports.getFirst().toString());
            run.measure("java-sound-2" + suffix(attempt), reports.getLast().toString());
            run.measure("longest-wait-ms" + suffix(attempt), starvation.millis());
            run.measure("underruns" + suffix(attempt), underruns);
            var common = reports.getFirst().breaks().stream().filter(gap -> reports.getLast().breaks().stream()
                    .anyMatch(found -> Math.abs(found.position() - gap.position()) <= LiveAudio.RATE / 50)).toList();
            var own = common;
            if (before != null) {
                var played = meter(sound).judge(before.sound(0));
                run.measure("before-the-cable" + suffix(attempt), played.toString());
                own = common.stream().filter(gap -> shared(gap, played, LiveAudio.RATE)).toList();
            }
            if (starvation.millis() > STARVED_MILLIS && !own.isEmpty()) {
                run.expect("loss-told", underruns > 0, "a pause without an underrun: " + own);
                return null;
            }
            if (before == null && !own.isEmpty() && attempt < RUNS) {
                run.measure("broken" + suffix(attempt), "by the session or by the cable");
                return null;
            }
            var losses = own;
            return () -> {
                var report = reports.getFirst().breaks().size() <= reports.getLast().breaks().size() ? reports.getFirst()
                        : reports.getLast();
                // all of it but the block the last frames fall into
                run.expect("heard", report.first() >= 0 && report.last() - report.first() >= sound[0].length - LiveAudio.RATE / 50,
                        "not all that was written came out: " + report);
                whole(run, report, LiveAudio.RATE);
                run.expect("no-loss", losses.isEmpty(), "breaks on a machine that kept up: " + losses);
            };
        }
    }

    @TestFactory
    @DisplayName("a shared capture beside an exclusive stream of its device goes on, or fails once")
    Stream<DynamicTest> besideExclusive() throws Exception {
        return Check.of(ContinuityLiveTest.class).cases("beside-exclusive", List.of(new Case<>("input", "shared", 0),
                new Case<>("loopback", "device", 1)), (kind, run) -> {
            var cable = LiveAudio.cable();
            var before = SystemState.read();
            LiveAudio.requireQuiet(before);
            var sound = LiveAudio.sound(401, 25);
            var exclusive = options().shareMode(AudioShareMode.EXCLUSIVE).build();
            try (var player = cable.player(sound); var recording = new Recording(kind == 0
                    ? AudioDevices.openCapture(cable.input(), options().build())
                    : AudioDevices.openLoopback(cable.output(), options().build()))) {
                player.go();
                // a cable that nobody played to may hand out its first sound late
                for (var waited = 0; waited < 50 && recording.frames() <= LiveAudio.RATE; waited++) {
                    Thread.sleep(100);
                }
                var had = recording.frames();
                String refused = null;
                try (var _ = kind == 0 ? AudioDevices.openCapture(cable.input(), exclusive)
                        : AudioDevices.openPlayback(cable.output(), exclusive)) {
                    Thread.sleep(3_000);
                } catch (CaptureException busy) {
                    refused = busy.getClass().getSimpleName();
                }
                run.measure("exclusive", refused == null ? "opened" : "refused: " + refused);
                var during = recording.frames();
                Thread.sleep(Duration.ofSeconds(5));
                var after = recording.frames();
                run.measure("frames", List.of(had, during, after));
                run.measure("failures", recording.failures());
                run.expect("before", had > LiveAudio.RATE, "nothing recorded before: " + had);
                var once = recording.failures().size() == 1 && recording.ended();
                // the player of a loopback ends with the shared mode, and then silence is right
                var goesOn = recording.failures().isEmpty() && after - during > LiveAudio.RATE * 4;
                run.expect("goes-on-or-fails-once", once || goesOn, "frames before, during and after " + had + ", " + during
                        + ", " + after + ", failures " + recording.failures() + ", ended " + recording.ended());
            } finally {
                SystemState.unchanged(run, before);
            }
        });
    }
}

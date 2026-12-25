package com.github.auties00.smalt.capture.harness;

import com.github.auties00.smalt.capture.harness.meter.ContinuityMeter;
import com.github.auties00.smalt.capture.harness.meter.Noise;
import com.github.auties00.smalt.capture.harness.sim.SimLoader;
import com.github.auties00.smalt.capture.harness.sim.SimWindows;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Runs the audio sessions of macOS and Windows on simulated systems, in simulated time, on any machine. */
@Tag("harness")
@Tag("harness-replay")
@DisplayName("Audio sessions on simulated systems")
class AudioReplayTest {
    /**
     * The longest a session may take to go on after a change, in milliseconds: the five seconds the README gives a
     * headset that switches its profile, the only limit it states for following a device.
     */
    private static final long GOES_ON_MILLIS = 5_000;

    /**
     * The longest until a failure is told, in milliseconds: a tap that delivers nothing is rebuilt after two seconds and
     * given up after two rebuilds, as the README says, and any other failure is known sooner.
     */
    private static final long FAILS_MILLIS = 3 * 2_000 + 1_000;

    /** What a session does after a change. */
    private enum Outcome {
        /** Every frame arrives, none is lost: the change does not concern the session. */
        UNTOUCHED,
        /** The sound comes back within the limit, and no read fails. */
        GOES_ON,
        /** One read fails with the failure named, and every later one reports the end. */
        FAILS,
        /** Either of the last two. */
        GOES_ON_OR_FAILS,
        /** Nothing sounds any more, which is right: reads wait, and none fails. */
        QUIET
    }

    private record Cell(String change, Outcome outcome, String failure, int code) {
    }

    private static Case<Cell> cell(String system, String session, String change, Outcome outcome, String failure, int code) {
        return new Case<>(system + "/" + session, change, new Cell(session + (change.equals("steady") ? "" : "-"
                + change.replaceFirst("-0x.*", "")), outcome, failure, code));
    }

    private static Case<Cell> mac(String session, String change, Outcome outcome, String failure) {
        return cell("macos", session, change, outcome, failure, 0);
    }

    private static Case<Cell> windows(String session, String change, Outcome outcome, String failure, int code) {
        return cell("windows", session, change + (code == 0 ? "" : "-0x" + Integer.toHexString(code)), outcome, failure, code);
    }

    private static final String GONE = "DeviceUnavailable";

    private static final String FAILED = "DeviceFailure";

    private static List<Case<Cell>> cells() {
        var cells = new ArrayList<>(List.of(
                mac("loopback", "steady", Outcome.UNTOUCHED, null),
                mac("loopback", "switch", Outcome.UNTOUCHED, null),
                mac("loopback", "removed", Outcome.FAILS, GONE),
                mac("loopback", "rate", Outcome.GOES_ON, null),
                mac("loopback", "stalled", Outcome.FAILS, FAILED),
                mac("loopback", "stalled-once", Outcome.GOES_ON, null),
                mac("loopback", "idle", Outcome.GOES_ON, null),
                mac("include", "switch", Outcome.GOES_ON, null),
                mac("include", "elsewhere", Outcome.UNTOUCHED, null),
                mac("include", "late", Outcome.GOES_ON, null),
                mac("include", "exit", Outcome.QUIET, null),
                mac("include", "removed", Outcome.GOES_ON_OR_FAILS, GONE),
                mac("include", "rate", Outcome.GOES_ON, null),
                mac("exclude", "switch", Outcome.GOES_ON, null),
                mac("capture", "steady", Outcome.UNTOUCHED, null),
                mac("capture", "switch", Outcome.UNTOUCHED, null),
                mac("capture", "removed", Outcome.FAILS, GONE),
                mac("capture", "rate", Outcome.GOES_ON, null),
                mac("playback", "removed", Outcome.FAILS, GONE)));
        for (var session : List.of("capture", "loopback", "playback")) {
            cells.add(windows(session, "removed", Outcome.FAILS, GONE, 0));
            // the audio service restarted, and the engine lost its resources
            cells.add(windows(session, "failed", Outcome.FAILS, FAILED, SimWindows.SERVICE_NOT_RUNNING));
            cells.add(windows(session, "failed", Outcome.FAILS, FAILED, SimWindows.RESOURCES_INVALIDATED));
        }
        for (var session : List.of("capture", "loopback")) {
            cells.add(windows(session, "steady", Outcome.UNTOUCHED, null, 0));
            cells.add(windows(session, "silenced", Outcome.UNTOUCHED, null, 0));
            cells.add(windows(session, "switch", Outcome.UNTOUCHED, null, 0));
        }
        return cells;
    }

    private static Map<String, Object> run(Case<?> input, String name, int code) throws Exception {
        return input.format().startsWith("macos") ? SimLoader.run(MacAudioScenario.class, name, new int[0])
                : SimLoader.run(WindowsAudioScenario.class, name, code);
    }

    @TestFactory
    @DisplayName("a session goes on after a change, or fails once")
    Stream<DynamicTest> changes() throws Exception {
        var cells = cells();
        return Check.of(AudioReplayTest.class).cases("change", cells.stream()
                .map(input -> new Case<>(input.format(), input.name(), input)).toList(), (input, run) -> {
            var cell = input.input();
            var result = run(input, cell.change, cell.code);
            var tail = (float[][]) result.remove("tail");
            var played = (float[][]) result.remove("played");
            result.forEach(run::measure);
            var failures = (List<?>) result.get("failures");
            var once = failures.equals(List.of(String.valueOf(cell.failure))) && ended(result)
                       && number(result, "failedMillis") <= (cell.change.contains("stalled") ? FAILS_MILLIS : GOES_ON_MILLIS);
            switch (cell.outcome) {
                case UNTOUCHED -> untouched(run, result);
                case GOES_ON -> {
                    run.expect("goes-on", goesOn(result), "no sound within " + GOES_ON_MILLIS + " ms: " + result);
                    if (tail != null) {
                        converted(run, tail, played);
                    } else {
                        run.expect("exact", number(result, "wrong") == 0, "frames that are not the sound's: " + result);
                    }
                }
                case FAILS -> run.expect("fails-once", once, "not one " + cell.failure + " and then the end: " + result);
                case GOES_ON_OR_FAILS -> run.expect("goes-on-or-fails", once || goesOn(result),
                        "neither goes on nor fails once with " + cell.failure + ": " + result);
                case QUIET -> run.expect("quiet", failures.isEmpty() && result.get("ended").equals(false),
                        "a read failed: " + result);
            }
        });
    }

    private static boolean ended(Map<String, Object> result) {
        // writes after the failure take the audio and drop it
        return result.containsKey("writesAfter") ? number(result, "writesAfter") > 0 && number(result, "sinceWriteMillis") < 1_000
                : result.get("ended").equals(true);
    }

    private static boolean goesOn(Map<String, Object> result) {
        var back = number(result, "backMillis");
        return ((List<?>) result.get("failures")).isEmpty() && result.get("ended").equals(false) && back >= 0
               && back <= GOES_ON_MILLIS && number(result, "quietMillis") < 1_000;
    }

    /** Judges what a session converts from the new rate of its device, 44.1 kHz, to its own. */
    private static void converted(CaseRun run, float[][] tail, float[][] played) {
        var reference = Noise.lowPass(Noise.resample(Noise.lowPass(centered(played), 0.45), 44_100, 48_000), 0.3);
        var recording = Noise.lowPass(centered(tail), 0.3);
        // the filters of two converters differ, which 0.99 allows for: noise 17 dB below the sound
        var report = new ContinuityMeter(reference, 48_000, 0.99, 0.5).aligned(recording).judge(recording);
        run.measure("converted", report.toString());
        // a second, less the blocks at its ends, where the filters run out of sound
        run.expect("converted", report.count(ContinuityMeter.Verdict.RIGHT) >= 96 && report.breaks().isEmpty(),
                "not the sound at the new rate: " + report);
    }

    /** Returns channels without their mean, which would hide a difference between two sounds. */
    private static float[][] centered(float[][] channels) {
        var result = new float[channels.length][];
        for (var channel = 0; channel < channels.length; channel++) {
            var mean = 0.0;
            for (var sample : channels[channel]) {
                mean += sample / (double) channels[channel].length;
            }
            result[channel] = channels[channel].clone();
            for (var frame = 0; frame < result[channel].length; frame++) {
                result[channel][frame] -= (float) mean;
            }
        }
        return result;
    }

    private static void untouched(CaseRun run, Map<String, Object> result) {
        run.expect("no-failure", ((List<?>) result.get("failures")).isEmpty() && result.get("ended").equals(false),
                "a read failed or ended: " + result);
        // half a second for the start of the device
        run.expect("sound", number(result, "right") >= 48_000L * 31, "the sound is not there: " + result);
        run.expect("exact", number(result, "wrong") == 0, "frames that are not the sound's: " + result);
        run.expect("no-loss", number(result, "breaks") == 0 && number(result, "overruns") == 0, "frames lost: " + result);
        // a frame lasts 21 microseconds, and a stamp counts microseconds
        run.expect("stamps", number(result, "stampErrorMicros") <= 50, "the stamps drift from the sound: " + result);
        run.expect("time", number(result, "timeErrorMicros") <= 50, "a stamp is not the time since the opening: " + result);
        // a device starts and hands over a block of ten milliseconds, or a little more
        run.expect("from-start", number(result, "startMillis") <= 30, "the start is missing: " + result);
        run.expect("to-end", number(result, "endMillis") <= 30, "the end is missing: " + result);
        run.expect("delay", number(result, "delayErrorMicros") <= 50, "the delay is not the age of the sound: " + result);
    }

    private static long number(Map<String, Object> result, String key) {
        return ((Number) result.get(key)).longValue();
    }

    private record Gate(int on, int off, int block, int phase) {
    }

    @TestFactory
    @DisplayName("sound gated by exact digital silence is recorded whole (macOS)")
    Stream<DynamicTest> gates() throws Exception {
        var cases = new ArrayList<Case<Gate>>();
        // on and off in tenths of a millisecond: beeps, tracker music, a noise gate
        for (var gate : new int[][]{{300, 200}, {300, 50}, {200, 100}, {500, 90}, {250, 120}, {1000, 20}}) {
            for (var block : new int[]{256, 480, 512, 1024}) {
                for (var phase : new int[]{0, 211}) {
                    cases.add(new Case<>("macos/loopback", gate[0] / 10 + "ms-on-" + gate[1] / 10 + "ms-off-" + block + "-"
                            + phase, new Gate(gate[0], gate[1], block, phase)));
                }
            }
        }
        return Check.of(AudioReplayTest.class).cases("gate", cases, (gate, run) -> {
            var result = SimLoader.<Map<String, Object>>run(MacAudioScenario.class, "gate",
                    new int[]{gate.on, gate.off, gate.block, gate.phase});
            result.forEach(run::measure);
            run.expect("no-rebuild", number(result, "rebuilds") == 0, result.get("rebuilds") + " rebuilds of a whole tap in a minute");
            run.expect("no-loss", number(result, "breaks") == 0 && number(result, "wrong") == 0
                    && number(result, "right") > 48_000L * 59, "the recording is not whole: " + result);
        });
    }

    @TestFactory
    @DisplayName("a session tells the state of the echo canceller, and follows the output the echo comes from (macOS)")
    Stream<DynamicTest> voice() throws Exception {
        return Check.of(AudioReplayTest.class).cases("voice", List.of(new Case<>("macos/capture", "state", "voice-state"),
                new Case<>("macos/capture", "switch", "voice-switch")), (name, run) -> {
            var result = SimLoader.<Map<String, Object>>run(MacAudioScenario.class, name, new int[0]);
            result.forEach(run::measure);
            if (name.equals("voice-state")) {
                run.expect("state", result.equals(Map.of("bypass 0", "APPLIED", "bypass 1", "NOT_APPLIED", "bypass -1",
                        "UNKNOWN", "off", "OFF")), "the unit's own answers read as " + result);
            } else {
                var back = number(result, "backMillis");
                run.expect("applied", result.get("before").equals("APPLIED"), "not applied before the switch: " + result);
                run.expect("follows", back >= 0 && back <= GOES_ON_MILLIS,
                        "the echo of the new default output is not cancelled within " + GOES_ON_MILLIS + " ms: " + result);
            }
        });
    }

    @TestFactory
    @DisplayName("a playback plays every frame once, and restarts only after a late cycle")
    Stream<DynamicTest> playback() throws Exception {
        return Check.of(AudioReplayTest.class).cases("playback", List.of(new Case<>("macos/playback", "steady", "playback"),
                new Case<>("macos/playback", "late-cycles", "playback-late"), new Case<>("macos/playback", "own-broken", "own-broken"),
                new Case<>("windows/playback", "steady", "playback")).stream()
                .map(input -> new Case<>(input.format(), input.name(), input)).toList(), (input, run) -> {
            var result = run(input, input.input(), 0);
            result.forEach(run::measure);
            if (input.input().equals("own-broken")) {
                // a loopback has the playback of its own process start again, a gap of a second at most
                run.expect("realigned", number(result, "rightInFiveSeconds") >= 48_000L * 4,
                        "the process's own sound stays broken: " + result);
                return;
            }
            var windows = input.format().startsWith("windows");
            run.expect("complete", number(result, "played") == (windows ? 96_000 : 480_000) && number(result, "wrong") == 0,
                    "not every frame was played once, in order: " + result);
            if (!windows) {
                var restarts = number(result, "restarts");
                // at most once a second, for two seconds of late cycles
                run.expect("restarts", input.input().equals("playback") ? restarts == 0 : restarts >= 1 && restarts <= 3,
                        restarts + " restarts");
            }
        });
    }

    @TestFactory
    @DisplayName("a loopback waits for the answer to the permission prompt, and a refusal ends it (macOS)")
    Stream<DynamicTest> permission() throws Exception {
        return Check.of(AudioReplayTest.class).cases("permission", List.of(new Case<>("macos/loopback", "refused", "loopback-refused")),
                (name, run) -> {
                    var result = SimLoader.<Map<String, Object>>run(MacAudioScenario.class, name, new int[0]);
                    result.forEach(run::measure);
                    run.expect("waits", result.get("waited").equals(true), "did not wait for the answer: " + result);
                    run.expect("fails-once", result.get("failures").equals(List.of("AccessDenied")) && ended(result),
                            "not one AccessDenied and then the end: " + result);
                });
    }

    @TestFactory
    @DisplayName("frames lost below the application are told to it (Windows)")
    Stream<DynamicTest> losses() throws Exception {
        return Check.of(AudioReplayTest.class).cases("loss", List.of(new Case<>("windows/capture", "glitch", "capture-lost"),
                new Case<>("windows/loopback", "glitch", "loopback-lost")), (name, run) -> {
            var result = SimLoader.<Map<String, Object>>run(WindowsAudioScenario.class, name, 0);
            result.forEach(run::measure);
            run.expect("found", number(result, "lost") == 4_800 && number(result, "breaks") == 1,
                    "the simulated loss is not in the recording: " + result);
            var counted = number(result, "overruns") == 4_800;
            var stamped = number(result, "stampErrorMicros") <= 50;
            run.expect("told", counted || stamped, "neither the overruns nor the stamps tell of the loss: " + result);
            if (!counted) {
                run.measure("report.not-counted", "overruns() counts " + result.get("overruns") + " of 4800 frames that Windows "
                        + "reported lost (AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY); only a jump of timestampMicros() tells");
            }
        });
    }

    @TestFactory
    @DisplayName("frames a slow reader loses are counted")
    Stream<DynamicTest> overruns() throws Exception {
        return Check.of(AudioReplayTest.class).cases("overrun", List.of(new Case<>("windows/capture", "paused", ""),
                new Case<>("macos/capture", "paused", "")).stream().map(input -> new Case<>(input.format(), input.name(), input))
                .toList(), (input, run) -> {
            var result = run(input, "capture-paused", 0);
            result.forEach(run::measure);
            // the queue holds one second, and the reader stops for three
            run.expect("lost", number(result, "lost") >= 48_000, "nothing was lost: " + result);
            run.expect("counted", number(result, "lost") == number(result, "overruns"),
                    result.get("lost") + " frames lost, " + result.get("overruns") + " counted");
        });
    }

    @TestFactory
    @DisplayName("the volume and the mute are those of the device's own control (Windows)")
    Stream<DynamicTest> volume() throws Exception {
        return Check.of(AudioReplayTest.class).cases("volume", List.of(new Case<>("windows/output", "levels", "volume")),
                (name, run) -> {
                    var result = SimLoader.<Map<String, Object>>run(WindowsAudioScenario.class, name, 0);
                    result.forEach(run::measure);
                    for (var pair : (List<?>) result.get("levels")) {
                        var levels = (List<?>) pair;
                        run.expect("level", levels.get(0).equals(levels.get(1)), "level " + levels.get(0) + " is "
                                + levels.get(1) + " on the other side");
                    }
                    run.expect("mute", result.get("muted").equals(List.of(true, true)), "muted: " + result.get("muted"));
                    run.expect("others", result.get("others").equals(List.of(1f, 1f)), "another device changed: " + result);
                });
    }

    @TestFactory
    @DisplayName("the lists and the events of the devices are the system's")
    Stream<DynamicTest> devices() throws Exception {
        return Check.of(AudioReplayTest.class).cases("devices", List.of(new Case<>("macos/audio", "dock", ""),
                new Case<>("windows/audio", "dock", "")).stream().map(input -> new Case<>(input.format(), input.name(), input))
                .toList(), (input, run) -> {
            var result = run(input, "devices", 0);
            result.forEach(run::measure);
            run.expect("outputs", result.get("outputs").equals(List.of("speakerstrue", "headphonesfalse")), result.toString());
            run.expect("default-listed", ((List<?>) result.get("listed")).getFirst().toString().startsWith("docktrue"),
                    result.toString());
            for (var event : List.of("added", "default", "removed")) {
                var expected = event.equals("added") ? "DeviceAdded" : event.equals("default") ? "DefaultChanged" : "DeviceRemoved";
                var events = ((List<?>) result.get(event)).stream().map(Object::toString)
                        .filter(text -> text.startsWith(expected) && text.contains("dock")).count();
                run.expect("event-" + event, events == 1, events + " events " + expected + " of the dock: " + result.get(event));
            }
        });
    }
}

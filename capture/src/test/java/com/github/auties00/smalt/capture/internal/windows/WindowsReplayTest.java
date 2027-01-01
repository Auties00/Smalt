package com.github.auties00.smalt.capture.internal.windows;

import com.github.auties00.smalt.capture.audio.VoiceProcessingState;
import com.github.auties00.smalt.capture.harness.sim.SimLoader;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Replays the native logic of the Windows backend that decides without a device. */
@Tag("harness")
@Tag("harness-replay")
@DisplayName("Windows screen sessions and voice states, replayed")
class WindowsReplayTest {
    private static final VoiceProcessingState APPLIED = VoiceProcessingState.APPLIED;

    private static final VoiceProcessingState NOT_APPLIED = VoiceProcessingState.NOT_APPLIED;

    private static final VoiceProcessingState UNKNOWN = VoiceProcessingState.UNKNOWN;

    private record Lists(int stream, VoiceProcessingState endpoint, VoiceProcessingState expected) {
    }

    /**
     * Takes the states from what {@code AudioCaptureSession.voiceProcessing()} and the README promise: APPLIED while an
     * effect list names an echo canceller that is on; the endpoint's list completes that of the stream, which does not
     * name the cancellers of older drivers, so without it nobody can tell, and UNKNOWN is "where the OS does not tell".
     */
    @TestFactory
    @DisplayName("the state of the echo canceller is unknown when a list that could name it cannot be read")
    Stream<DynamicTest> voiceStates() throws Exception {
        return Check.of(WindowsReplayTest.class).cases("voice", List.of(
                new Case<>("windows/capture", "stream-on", new Lists(WasapiEffects.ON, UNKNOWN, APPLIED)),
                new Case<>("windows/capture", "stream-off", new Lists(WasapiEffects.LISTED_OFF, UNKNOWN, NOT_APPLIED)),
                new Case<>("windows/capture", "endpoint-on", new Lists(WasapiEffects.NOT_LISTED, APPLIED, APPLIED)),
                new Case<>("windows/capture", "neither-lists-it", new Lists(WasapiEffects.NOT_LISTED, NOT_APPLIED, NOT_APPLIED)),
                new Case<>("windows/capture", "endpoint-unreadable", new Lists(WasapiEffects.NOT_LISTED, UNKNOWN, UNKNOWN)),
                new Case<>("windows/capture", "endpoint-missing", new Lists(WasapiEffects.NOT_LISTED, null, UNKNOWN)),
                new Case<>("windows/capture", "windows-10-on", new Lists(WasapiEffects.UNREAD, APPLIED, APPLIED)),
                new Case<>("windows/capture", "windows-10-none", new Lists(WasapiEffects.UNREAD, NOT_APPLIED, NOT_APPLIED)),
                new Case<>("windows/capture", "neither-readable", new Lists(WasapiEffects.UNREAD, UNKNOWN, UNKNOWN))),
                (lists, run) -> {
                    var state = WasapiEffects.combine(lists.stream, lists.endpoint);
                    run.expect("state", state == lists.expected, state + ", not " + lists.expected);
                });
    }

    @TestFactory
    @DisplayName("a screen session delivers every change, in order and in time, and ends or fails once")
    Stream<DynamicTest> screens() throws Exception {
        return Check.of(WindowsReplayTest.class).cases("screen", Stream.of("moving", "resting", "fallback", "ended", "failed",
                "slow-reader").map(name -> new Case<>("windows/screen", name, name)).toList(), (name, run) -> {
            var result = SimLoader.<Map<String, Object>>run(ScreenWorkerScenario.class, name);
            result.forEach(run::measure);
            var painted = number(result, "painted");
            run.expect("rising", result.get("rising").equals(true), "the pictures come out of order: " + result);
            if (name.equals("slow-reader")) {
                // five reads a second: each gets a picture no older than the one the last read ended with and a tick
                run.expect("newest", number(result, "oldestMicros") <= 34_000, "an old picture: " + result);
            } else {
                run.expect("every-change", number(result, "distinct") == painted, "pictures missing: " + result);
                run.expect("in-time", number(result, "oldestMicros") <= 1_000, "pictures kept back: " + result);
                run.expect("newest", number(result, "last") == painted - 1, "stopped before the last picture: " + result);
            }
            // a tick lasts a thirtieth of a second
            run.expect("stamps", number(result, "stampError") <= 34_000, "a stamp is not the time of its picture: " + result);
            run.expect("new-stamps", number(result, "stampAge") <= 34_000, "a repeated picture has an old stamp: " + result);
            run.expect("region", ((List<?>) result.get("configured")).size() == number(result, "opened") && ((List<?>) result.get("configured")).stream().allMatch("10,20,64,48"::equals)
                    && result.get("size").equals("64x48"), "not the region asked for: " + result);
            run.expect("failures", result.get("failures").equals(name.equals("failed") ? List.of("DeviceFailure") : List.of()),
                    "failures " + result.get("failures"));
            var over = name.equals("ended") || name.equals("failed");
            run.expect("end", (number(result, "ends") > 0) == over, "ends: " + result);
            if (!over) {
                // thirty pictures a second for ten seconds, less one at either end
                run.expect("looks", number(result, "asked") >= 299, "the source was not looked at every tick: " + result);
                run.expect("goes-on", number(result, "delivered") >= (name.equals("slow-reader") ? 49 : 299),
                        "too few pictures: " + result);
            }
            run.expect("released", number(result, "closed") == (name.equals("fallback") ? 2 : 1), "grabbers closed: " + result);
        });
    }

    private static long number(Map<String, Object> result, String key) {
        return ((Number) result.get(key)).longValue();
    }
}

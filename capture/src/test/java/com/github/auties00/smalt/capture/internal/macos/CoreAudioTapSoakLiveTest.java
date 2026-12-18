package com.github.auties00.smalt.capture.internal.macos;

import com.github.auties00.smalt.capture.exception.CaptureException;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Runs the tap sessions of {@link CoreAudioTapLiveTest} round after round in one JVM, for the tap soak
 * (.github/workflows/tap-soak.yml), which counts the sessions whose stream starts late or breaks. Opt-in:
 * {@code SMALT_TEST_TAP_SOAK_ROUNDS} sets the rounds, {@code SMALT_TEST_TAP_SOAK_MINUTES} the time after which
 * no round starts, {@code SMALT_TEST_TAP_SOAK_KINDS} the comma-separated sessions of a round (all of them by
 * default), and {@code SMALT_TEST_TAP_SOAK_LOG} the file that receives each session's report and outcome, one
 * line each.
 */
@DisplayName("CoreAudio process tap soak (live)")
class CoreAudioTapSoakLiveTest {
    /** The log of the reports and outcomes. */
    private static PrintWriter log;

    /** The audio object of the loopback output, whose rate each session leaves as it found it. */
    private static int device;

    /** The rate of the loopback output before the first session. */
    private static double rate;

    @BeforeAll
    static void requireOptIn() throws IOException {
        Skip.unless(rounds() > 0, "opt-in:capture-tap-soak", "set SMALT_TEST_TAP_SOAK_ROUNDS to soak the process taps");
        CoreAudioTapLiveTest.requireMac();
        try {
            device = CoreAudioDevices.resolve(CoreAudioTapLiveTest.output().id());
        } catch (CaptureException exception) {
            throw new IOException(exception);
        }
        rate = CoreAudio.doubleProperty(device, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, 0);
        var file = Skip.setting("smalt.test.tapSoakLog", "SMALT_TEST_TAP_SOAK_LOG");
        log = new PrintWriter(file.isEmpty() ? System.out : Files.newOutputStream(Path.of(file), StandardOpenOption.CREATE,
                StandardOpenOption.APPEND), true, StandardCharsets.UTF_8);
        CoreAudioTapLiveTest.reports = report -> {
            System.out.println(report);
            synchronized (CoreAudioTapSoakLiveTest.class) {
                log.println("report\t" + report);
            }
        };
    }

    /** {@return the rounds to run, {@code 0} when the soak was not asked for} */
    private static int rounds() {
        var rounds = Skip.setting("smalt.test.tapSoakRounds", "SMALT_TEST_TAP_SOAK_ROUNDS");
        return rounds.isBlank() ? 0 : Integer.parseInt(rounds.strip());
    }

    @AfterAll
    static void closeLog() {
        CoreAudioTapLiveTest.reports = System.out::println;
        if (log != null) {
            log.flush();
        }
    }

    @TestFactory
    @DisplayName("the tap sessions, round after round")
    Stream<DynamicTest> soak() {
        var test = new CoreAudioTapLiveTest();
        Map<String, Executable> all = new LinkedHashMap<>();
        all.put("correlation", test::correlation);
        all.put("converted", test::converted);
        all.put("processLoopback", test::processLoopback);
        all.put("startsIdle", test::startsIdle);
        all.put("beside", test::beside);
        all.put("twoTaps", test::twoTaps);
        all.put("rateChange", test::rateChange);
        var setting = Skip.setting("smalt.test.tapSoakKinds", "SMALT_TEST_TAP_SOAK_KINDS");
        List<String> kinds = setting.isBlank() ? new ArrayList<>(all.keySet())
                : Arrays.stream(setting.split(",")).map(String::strip).filter(kind -> !kind.isEmpty()).toList();
        for (var kind : kinds) {
            if (!all.containsKey(kind)) {
                throw new IllegalArgumentException("no tap session " + kind + "; the sessions are " + all.keySet());
            }
        }
        var minutes = Skip.setting("smalt.test.tapSoakMinutes", "SMALT_TEST_TAP_SOAK_MINUTES");
        var deadline = System.nanoTime() + Duration.ofMinutes(minutes.isBlank() ? 1_000 : Long.parseLong(minutes.strip())).toNanos();
        return IntStream.rangeClosed(1, rounds()).boxed().takeWhile(round -> System.nanoTime() < deadline).flatMap(round -> kinds.stream().map(kind ->
                DynamicTest.dynamicTest("round " + round + " " + kind, () -> {
                    synchronized (CoreAudioTapSoakLiveTest.class) {
                        log.println("session\t" + round + "\t" + kind);
                    }
                    var outcome = "passed";
                    try {
                        assertTimeoutPreemptively(Duration.ofSeconds(45), all.get(kind));
                    } catch (Throwable failure) {
                        var message = String.valueOf(failure.getMessage()).replace('\n', ' ').replace('\t', ' ');
                        outcome = "failed\t" + failure.getClass().getSimpleName() + ": " + message;
                        throw failure;
                    } finally {
                        // a session that timed out left its rate change behind
                        if (CoreAudio.doubleProperty(device, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, rate) != rate) {
                            CoreAudio.setDoubleProperty(device, CoreAudio.NOMINAL_SAMPLE_RATE, CoreAudio.SCOPE_GLOBAL, rate);
                            Thread.sleep(500);
                        }
                        synchronized (CoreAudioTapSoakLiveTest.class) {
                            log.println("outcome\t" + round + "\t" + kind + "\t" + outcome);
                        }
                    }
                })));
    }
}

package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A training that trained nothing says so: it refuses, or ends as soon as nothing is left to run, names what failed and
 * why, and never reports that it converged. The list of compiled methods the JVM prints is the judge of what was
 * trained.
 */
@Tag("harness")
@Tag("harness-training")
@DisplayName("A useless training run says so")
class UselessRunTest {
    /** Modules enough for Smalt on the class path; without {@code jdk.jfr} there is no Flight Recorder. */
    private static final String WITHOUT_RECORDER = "--limit-modules=java.base,java.management,java.desktop,"
            + "java.net.http,jdk.management,jdk.incubator.vector";

    /**
     * A run to judge.
     *
     * @param kind the name of its workloads in {@link Training}
     * @param options options of its JVM
     * @param cycles the most cycles it may go through: those with a workload left to run
     * @param failures what the report has to name, workload and cause
     * @param useful whether it trains something
     */
    private record Run(String kind, List<String> options, int cycles, Map<String, String> failures, boolean useful) {
    }

    private static List<Case<Run>> cases() {
        var both = Map.of("no-device", "cause one", "no-library", "cause two");
        var rounds = Map.of("first", "cause one", "second", "cause two");
        var any = Integer.MAX_VALUE;
        return Stream.of(new Run("setups-fail", List.of(), 0, both, false),
                new Run("rounds-throw", List.of(), 1, rounds, false),
                new Run("rounds-throw-later", List.of(), 2, rounds, false),
                new Run("empty-workload", List.of(), any, Map.of(), false),
                new Run("tracked-nothing", List.of(), any, Map.of(), false),
                new Run("no-c2", List.of("-XX:TieredStopAtLevel=1"), any, Map.of(), false),
                new Run("no-recorder", List.of(WITHOUT_RECORDER), any, Map.of(), false),
                // the two that work show that the rules can hold
                new Run("one-fails", List.of(), any, Map.of("no-device", "cause one"), true),
                new Run("work", List.of(), any, Map.of(), true))
                .map(run -> new Case<>("run", run.kind(), run)).toList();
    }

    @TestFactory
    @DisplayName("a run reports what it trained and no more")
    Stream<DynamicTest> reports() throws Exception {
        return Check.of(UselessRunTest.class).cases("train", cases(), UselessRunTest::judge);
    }

    private static void judge(Run input, CaseRun run) throws Exception {
        var options = new ArrayList<>(List.of("--add-modules=jdk.incubator.vector", "-XX:+PrintCompilation"));
        options.addAll(input.options());
        var child = Child.run(Map.of(), System.getProperty("java.class.path"), options, Training.class.getName(),
                input.kind());
        var result = Json.parse(child.result());
        run.measure("result", result);
        if (input.kind().equals("no-recorder") == Boolean.TRUE.equals(Json.at(result, "jfr"))) {
            throw new IllegalStateException("the JVM has the wrong modules: " + result);
        }
        // "   1234  567 %  b  4       com.example.Type::method (12 bytes)"
        var compiled = Pattern.compile("^\\s*\\d+\\s+\\d+ .{5} +4 +" + Pattern.quote(Training.TRACKED)
                + "\\.\\S+::\\S+ .*bytes\\)$");
        var methods = child.output().stream().filter(line -> compiled.matcher(line).matches()).toList();
        run.measure("compiled", methods.size());
        run.measure("judge", "-XX:+PrintCompilation");
        var thrown = Json.at(result, "thrown");
        var summary = thrown != null ? thrown.toString() : Json.at(result, "summary").toString();
        var cycles = thrown != null ? 0 : ((Json.Num) Json.at(result, "cycles")).value();
        var converged = Boolean.TRUE.equals(Json.at(result, "converged"));
        run.expect("stops", cycles <= input.cycles(), "went through " + cycles + " cycles though no workload was left "
                + "after " + input.cycles() + ": " + summary);
        for (var failure : input.failures().entrySet()) {
            run.expect("named", summary.contains(failure.getKey()) && summary.contains(failure.getValue()),
                    failure.getKey() + " failed with \"" + failure.getValue() + "\", which is not in: " + summary);
        }
        if (input.useful()) {
            // the judge has to see what was compiled, or the rule below could never fail
            run.expect("trains", !methods.isEmpty() && thrown == null && converged, methods.size()
                    + " methods compiled, and the report is: " + summary);
        } else {
            run.expect("converged", !converged, "nothing of the tracked packages was seen compiled, but: " + summary);
            run.expect("says-so", thrown != null || summary.contains("not converged"), summary);
        }
    }
}

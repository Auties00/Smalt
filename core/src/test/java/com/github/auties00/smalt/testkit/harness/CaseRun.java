package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * One run of a case: the rules its check states, what it measured and the outside tools it asked. A broken rule does
 * not end the case, so that one run reports every rule that does not hold.
 */
public final class CaseRun {
    /** The time an outside tool has for one answer. */
    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    private final String check;
    private final String id;
    private final List<Differences.Difference> differences;
    private final Map<String, Object> measures = new LinkedHashMap<>();
    // a check may ask several tools side by side
    private final Set<String> judges = new ConcurrentSkipListSet<>();
    private final List<Map<String, Object>> broken = new ArrayList<>();
    private final StringBuilder failures = new StringBuilder();
    private int rules;
    private Verdict verdict = Verdict.PASS;
    private String error;

    CaseRun(String check, String id, List<Differences.Difference> differences) {
        this.check = check;
        this.id = id;
        this.differences = differences;
    }

    /**
     * States a rule.
     *
     * @param rule the stable name of the rule, which the list of legitimate differences refers to
     * @param holds whether it holds
     * @param message what was expected and what was found
     */
    public void expect(String rule, boolean holds, String message) {
        judge(rule, holds, message, null);
    }

    private void judge(String rule, boolean holds, String message, Long measured) {
        rules++;
        if (holds) {
            return;
        }
        var entry = new LinkedHashMap<String, Object>();
        entry.put("rule", rule);
        entry.put("message", message);
        var difference = Differences.find(differences, check, rule, id);
        if (difference.isPresent() && measured != null) {
            var ceiling = difference.get().ceiling();
            entry.put("ceiling", ceiling == null ? null : ceiling.value(measures));
            if (ceiling != null && measured > ceiling.value(measures)) {
                entry.put("message", message + "; beyond the ceiling of " + difference.get().id());
                difference = Optional.empty();
            }
        }
        if (difference.isPresent()) {
            entry.put("difference", difference.get().id());
            entry.put("approved", difference.get().approved());
            if (verdict == Verdict.PASS) {
                verdict = Verdict.DIFFERENCE;
            }
        } else {
            verdict = Verdict.FAIL;
            failures.append(rule).append(": ").append(entry.get("message")).append('\n');
        }
        broken.add(entry);
    }

    /**
     * States the rule that a measured value stays within a budget, and records both.
     *
     * @param rule the stable name of the rule
     * @param measured the measured value
     * @param budget the largest value allowed
     * @param reason where the budget comes from
     */
    public void atMost(String rule, long measured, long budget, String reason) {
        measure(rule, measured);
        measure(rule + ".budget", budget);
        judge(rule, measured <= budget, measured + ", more than the budget of " + budget + " (" + reason + ")",
                measured);
    }

    /**
     * Records a value for the report.
     *
     * @param name the name
     * @param value a number, a string, a list or a map
     */
    public void measure(String name, Object value) {
        measures.put(name, value);
    }

    /**
     * Asks an outside tool and returns its standard output. A tool that is not installed skips the case (or fails it
     * where {@code smalt.test.requireOracles} requires it); one that fails, hangs, crashes or answers nothing is an
     * error, never a pass.
     *
     * @param tool the tool
     * @param arguments its arguments
     * @return the output
     */
    public byte[] judge(Oracle.Tool tool, String... arguments) throws IOException {
        var output = Oracle.run(tool, TIMEOUT, List.of(arguments));
        if (output.length == 0) {
            throw new IllegalStateException(tool.executable() + " answered nothing: " + List.of(arguments));
        }
        judges.add(tool.executable());
        return output;
    }

    /**
     * Asks an outside tool for JSON and returns the parsed answer; the rules of {@link #judge} apply.
     *
     * @param tool the tool
     * @param arguments its arguments
     * @return the root value, as {@link Json#parse} returns it
     */
    public Object judgeJson(Oracle.Tool tool, String... arguments) throws IOException {
        return Json.parse(new String(judge(tool, arguments), StandardCharsets.UTF_8));
    }

    void requireRules() {
        if (rules == 0) {
            throw new IllegalStateException("the case stated no rule");
        }
    }

    void end(Verdict verdict, Throwable failure) {
        this.verdict = verdict;
        this.error = verdict == Verdict.SKIP ? failure.getMessage() : failure.toString();
    }

    Verdict verdict() {
        return verdict;
    }

    String failures() {
        return failures.toString();
    }

    Map<String, Object> result() {
        var details = new LinkedHashMap<String, Object>();
        details.put("rules", rules);
        details.put("broken", broken);
        details.put("judges", List.copyOf(judges));
        details.put("measures", measures);
        if (error != null) {
            details.put("error", error);
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("verdict", verdict.id());
        result.put("details", details);
        return result;
    }
}

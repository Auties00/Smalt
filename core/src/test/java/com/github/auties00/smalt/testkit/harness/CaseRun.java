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
import java.util.TreeSet;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * One run of a case: the rules its check states, what it measured and the outside tools it asked. A broken rule does
 * not end the case, so that one run reports every rule that does not hold.
 */
public final class CaseRun {
    /** The time an outside tool has for one answer. */
    private static final Duration TIMEOUT = Duration.ofMinutes(5);

    /** The reason of a case that ended without a judgment. */
    static final String HOLLOW = "input:not-judged";

    private final String check;
    private final String id;
    private final List<Differences.Difference> differences;
    private final boolean asks;
    private final Map<String, Object> measures = new LinkedHashMap<>();
    // a check may ask several tools side by side
    private final Set<String> judges = new ConcurrentSkipListSet<>();
    private final Map<String, Set<String>> stated = new LinkedHashMap<>();
    private final Map<String, Integer> times = new LinkedHashMap<>();
    private final List<Map<String, Object>> broken = new ArrayList<>();
    private final StringBuilder failures = new StringBuilder();
    private int rules;
    private int looked;
    private Verdict verdict = Verdict.PASS;
    private String error;

    CaseRun(String check, String id, List<Differences.Difference> differences) {
        this(check, id, differences, true);
    }

    CaseRun(String check, String id, List<Differences.Difference> differences, boolean asks) {
        this.check = check;
        this.id = id;
        this.differences = differences;
        this.asks = asks;
    }

    /** Ends the rules of a body at the first question to an outside tool, in a run that asks none. */
    static final class Unasked extends IOException {
        Unasked(String tool) {
            super(tool + " is not asked in this run");
        }
    }

    /** {@return the name of the case} */
    public String id() {
        return id;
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
        looked++;
        stated.computeIfAbsent(rule, ignored -> new TreeSet<>()).addAll(judges);
        times.merge(rule, 1, Integer::sum);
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
        if (!asks) {
            throw new Unasked(tool.executable());
        }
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

    /**
     * Notes that what a tool said in an earlier case judges this one too, so that the rules name it whichever case came first.
     *
     * @param tool the tool
     */
    public void said(Oracle.Tool tool) {
        judges.add(tool.executable());
    }

    /**
     * Asks an outside tool and returns its output with what it wrote on standard error, for a rule about its warnings;
     * the rules of {@link #judge} apply, but the output may be empty when the tool warned about something.
     *
     * @param tool the tool
     * @param arguments its arguments
     * @return the outputs
     */
    public Oracle.Result ask(Oracle.Tool tool, String... arguments) throws IOException {
        var result = Oracle.execute(tool, TIMEOUT, null, List.of(arguments));
        if (result.exitCode() != 0) {
            throw new IllegalStateException(tool.executable() + " exited with " + result.exitCode() + ": "
                    + List.of(arguments) + "\n" + result.stderr());
        }
        if (result.stdout().length == 0 && result.stderr().isBlank()) {
            throw new IllegalStateException(tool.executable() + " answered nothing: " + List.of(arguments));
        }
        judges.add(tool.executable());
        return result;
    }

    /**
     * Returns whether a value was recorded.
     *
     * @param name the name of the value
     * @return whether {@link #measure} was called with it
     */
    public boolean measured(String name) {
        return measures.containsKey(name);
    }

    /**
     * States that a rule holds which something else has compared: a judge that answered, or an assertion of another
     * class. The comparison has to stand before the call, in the code that cannot reach it otherwise.
     *
     * @param rule the rule
     */
    public void checked(String rule) {
        judge(rule, true, "", null);
    }

    /**
     * States only that the case got here. No judge and no stated value has looked at a result, so this alone does not
     * make a case one that ran: it is skipped as {@link #HOLLOW}.
     *
     * @param rule what was reached
     */
    public void reached(String rule) {
        rules++;
    }

    /** {@return how many rules compared a result with a judge or with a stated value} */
    int looked() {
        return looked;
    }

    /** {@return the rules that compared something, each with the outside tools that had answered by then} */
    Map<String, Set<String>> stated() {
        return stated;
    }

    /** {@return how often each of those rules was stated} */
    Map<String, Integer> times() {
        return times;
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
        details.put("looked", looked);
        details.put("broken", broken);
        details.put("judges", List.copyOf(judges));
        details.put("measures", measures);
        // what two runs of the same case are compared by: how often each rule was stated, and the tools that had answered by then
        var ran = new LinkedHashMap<String, Object>();
        times.forEach((rule, count) -> ran.put(rule, count + " " + String.join("+", stated.get(rule))));
        details.put("ran", ran);
        if (error != null) {
            details.put("error", error);
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("verdict", verdict.id());
        result.put("details", details);
        return result;
    }
}

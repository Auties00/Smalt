package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Skip;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs the rules of a check outside its table of cases, for inputs that something else makes, and tells what they found.
 * A run may be told to ask no outside tool: the rules that need none are stated, and the first question ends the rest.
 */
public final class Rules {
    /**
     * A rule that does not hold and that no legitimate difference covers.
     *
     * @param rule the name of the rule
     * @param message what was expected and what was found
     */
    public record Broken(String rule, String message) {
    }

    private Rules() {
        throw new AssertionError();
    }

    /**
     * Starts a run.
     *
     * @param check the name of the check, as the list of legitimate differences spells it
     * @param id the id of the input
     * @param asks whether outside tools are asked
     * @return the run
     */
    public static CaseRun start(String check, String id, boolean asks) throws IOException {
        return new CaseRun(check, id, Differences.committed(), asks);
    }

    /** {@return the rules of a run that are broken, without those a legitimate difference covers} */
    public static List<Broken> broken(CaseRun run) {
        var broken = new ArrayList<Broken>();
        for (var entry : Json.list(run.result(), "details", "broken")) {
            if (entry instanceof Map<?, ?> map && !map.containsKey("difference")) {
                broken.add(new Broken((String) map.get("rule"), (String) map.get("message")));
            }
        }
        return List.copyOf(broken);
    }

    /** {@return the ids of the legitimate differences a run met} */
    public static List<String> differences(CaseRun run) {
        return Json.list(run.result(), "details", "broken").stream()
                .map(entry -> Json.at(entry, "difference")).filter(String.class::isInstance).map(String.class::cast)
                .distinct().toList();
    }

    /** {@return the rules of a run that do not hold for a legitimate difference, each with its id behind a tab} */
    public static List<String> excused(CaseRun run) {
        return Json.list(run.result(), "details", "broken").stream().filter(entry -> Json.at(entry, "difference") instanceof String)
                .map(entry -> Json.at(entry, "rule") + "\t" + Json.at(entry, "difference")).toList();
    }

    /** {@return the outside tools that answered in a run} */
    public static List<String> judges(CaseRun run) {
        return Json.list(run.result(), "details", "judges").stream().map(String::valueOf).toList();
    }

    /** {@return what a run measured, by name} */
    public static Map<String, Object> measures(CaseRun run) {
        var measures = new LinkedHashMap<String, Object>();
        if (Json.at(run.result(), "details", "measures") instanceof Map<?, ?> map) {
            map.forEach((name, value) -> measures.put(String.valueOf(name), value));
        }
        return measures;
    }

    /** {@return the rules a run stated} */
    public static int stated(CaseRun run) {
        return ((Number) Json.at(run.result(), "details", "rules")).intValue();
    }

    /** {@return the rules of a run that compared a result with a judge or with a stated value} */
    public static int looked(CaseRun run) {
        return run.looked();
    }

    /** {@return the rules of a run that compared something, each with the outside tools that had answered by then} */
    public static Map<String, Set<String>> compared(CaseRun run) {
        return run.stated();
    }

    /** {@return how often a run stated each of those rules} */
    public static Map<String, Integer> times(CaseRun run) {
        return run.times();
    }

    /** {@return the reason of an input that ended without a judgment} */
    public static String hollow() {
        return Skip.message(CaseRun.HOLLOW, "no judge and no stated value looked at a result");
    }

    /** {@return whether a failure is the end of a run that asks no outside tool} */
    public static boolean unasked(Throwable failure) {
        return failure instanceof CaseRun.Unasked;
    }
}

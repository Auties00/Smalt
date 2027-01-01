package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.testkit.harness.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * What a fuzzing run of a domain did, written to {@code <domain>.json} in the directory the {@code
 * smalt.structured.out} property names: how many inputs ran and how many were judged and why, the tools that answered,
 * the steps a missing tool left out, and how often each known bug was met. libFuzzer ends the JVM without warning, so
 * the file is written as the run goes on.
 */
final class Statistics {
    private static final long INTERVAL = 2_000_000_000L;

    private static final Map<String, Statistics> ALL = new HashMap<>();

    private final String domain;
    private final long started = System.nanoTime();
    private final Map<String, Integer> reasons = new TreeMap<>();
    private final Map<String, Integer> tools = new TreeMap<>();
    private final Map<String, Integer> differences = new TreeMap<>();
    private final Map<String, Integer> skips = new TreeMap<>();
    private final Map<String, Map<String, Object>> known = new TreeMap<>();
    private final Map<String, Integer> operations = new TreeMap<>();
    private final Map<String, Map<String, Object>> disagreements = new TreeMap<>();
    private final Map<String, Integer> checks = new TreeMap<>();
    private final Map<String, Integer> leftOut = new TreeMap<>();
    private final Map<String, Integer> hollow = new TreeMap<>();
    private long inputs;
    private long rules;
    private long alone;
    private long alongside;
    private long written;

    private Statistics(String domain) {
        this.domain = domain;
    }

    static Statistics of(String domain) {
        return ALL.computeIfAbsent(domain, Statistics::new);
    }

    void ran(Trial trial, long nanos) {
        inputs++;
        rules += trial.rules();
        trial.checks().keySet().forEach(check -> checks.merge(check, 1, Integer::sum));
        trial.leftOut().forEach(way -> leftOut.merge(way, 1, Integer::sum));
        trial.operations().forEach((name, count) -> operations.merge(name, count, Integer::sum));
        if (trial.asks()) {
            alongside += nanos;
        } else {
            alone += nanos;
        }
    }

    /** Counts an input at which nothing looked, by the reason it gave. */
    void hollow(Trial trial) {
        hollow.merge(trial.skips().iterator().next().replaceAll("(?s)] .*", "]"), 1, Integer::sum);
    }

    void judgedAgain(long nanos) {
        alongside += nanos;
    }

    void judged(Structured.Reason reason, Trial trial) {
        reasons.merge(reason.name().toLowerCase().replace('_', '-'), 1, Integer::sum);
        trial.judges().forEach(tool -> tools.merge(tool, 1, Integer::sum));
        trial.disagreements().forEach((signature, message) -> disagreements.computeIfAbsent(signature, ignored ->
                new LinkedHashMap<>(Map.of("count", 0, "message", message))).merge("count", 1, (count, one) ->
                (Integer) count + (Integer) one));
        trial.differences().forEach(id -> differences.merge(id, 1, Integer::sum));
        trial.skips().forEach(skip -> skips.merge(skip.replaceAll("(?s)] .*", "]"), 1, Integer::sum));
    }

    /** Counts a known bug; the plainest description that met it is kept. */
    void known(KnownBugs.Known row, Trial.Failure failure, Description description) {
        var entry = known.computeIfAbsent(row.id(), ignored -> new LinkedHashMap<>(Map.of("count", 0, "seconds",
                (System.nanoTime() - started) / 1_000_000_000L)));
        entry.merge("count", 1, (count, one) -> (Integer) count + (Integer) one);
        if (!(entry.get("size") instanceof Integer size) || description.size() < size) {
            entry.put("size", description.size());
            entry.put("signature", failure.signature());
            entry.put("message", failure.message());
            entry.put("description", description.toString());
        }
    }

    /** Writes the file, now or if the last one is some seconds old. */
    void write(boolean now) throws IOException {
        var time = System.nanoTime();
        if (!now && written != 0 && time - written < INTERVAL) {
            return;
        }
        written = time;
        var report = new LinkedHashMap<String, Object>();
        report.put("domain", domain);
        report.put("seconds", (time - started) / 1e9);
        report.put("inputs", inputs);
        report.put("rules", rules);
        report.put("hollow", hollow);
        report.put("checks", checks);
        report.put("leftOut", leftOut);
        report.put("secondsAlone", alone / 1e9);
        report.put("secondsJudged", alongside / 1e9);
        report.put("judged", reasons);
        report.put("judges", tools);
        report.put("skips", skips);
        report.put("operations", operations);
        report.put("differences", differences);
        report.put("disagreements", disagreements);
        report.put("known", known);
        var directory = Files.createDirectories(Path.of(System.getProperty("smalt.structured.out",
                "target/structured")));
        var temporary = directory.resolve(domain + ".tmp");
        Files.writeString(temporary, Json.write(report));
        Files.move(temporary, directory.resolve(domain + ".json"), StandardCopyOption.REPLACE_EXISTING);
    }
}

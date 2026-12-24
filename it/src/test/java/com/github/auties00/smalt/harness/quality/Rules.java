package com.github.auties00.smalt.harness.quality;

import com.github.auties00.smalt.testkit.harness.CaseRun;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * What an encoder is held to. Two tables of {@code tools/harness} state it:
 * <ul>
 *   <li>{@code quality-limits.tsv}, the gap to the reference encoder that is allowed. The owner decides it: until a row
 *       is approved its wide provisional limit is in force, which only a clear defect breaks;</li>
 *   <li>{@code quality.tsv}, the sizes and qualities of every case at the last accepted change. Encoders are
 *       deterministic, so any loss against it is a change of the code. It says nothing about whether the quality is
 *       good enough.</li>
 * </ul>
 */
final class Rules {
    /**
     * A row of the limits.
     *
     * @param pattern the case ids it applies to, with {@code *} for any text
     * @param rule the rule
     * @param limit the limit in force
     * @param approved whether the owner approved it
     */
    private record Limit(String pattern, String rule, double limit, boolean approved) {
    }

    private static List<Limit> limits;

    private static Map<String, Curve> recorded;

    /** The dips of the recorded cases, by their ids. */
    private static final Map<String, Double> DIPS = new HashMap<>();

    private Rules() {
        throw new AssertionError();
    }

    /** Returns the first row that applies to a rule of a case; a rule without one is a mistake in the table. */
    private static synchronized Limit row(String id, String rule) throws IOException {
        if (limits == null) {
            limits = rows("quality-limits.tsv", 7).stream().map(row -> new Limit(row[0], row[1], Double.parseDouble(
                    approved(row) ? row[3] : row[2]), approved(row))).toList();
        }
        return limits.stream().filter(limit -> limit.rule.equals(rule) && Pattern.matches(
                Pattern.quote(limit.pattern).replace("*", "\\E.*\\Q"), id)).findFirst().orElseThrow(() ->
                new IllegalStateException("quality-limits.tsv has no row for " + rule + " of " + id));
    }

    /** Returns the limit in force for a rule of a case, and records it. */
    static double limit(CaseRun run, String id, String rule) throws IOException {
        var row = row(id, rule);
        run.measure(rule + ".limit", row.limit);
        if (!row.approved) {
            run.measure(rule + ".approved", false);
        }
        return row.limit;
    }

    private static boolean approved(String[] row) {
        if (!row[6].matches("yes|no") || row[5].isBlank()) {
            throw new IllegalStateException("a limit needs a reason and yes or no: " + String.join("\t", row));
        }
        return row[6].equals("yes");
    }

    /**
     * States that a measured value is within its limit, and records both.
     *
     * @param run the run
     * @param id the id of the case
     * @param rule the rule
     * @param value the value, larger for worse
     * @param what what the value is, with its unit
     */
    static void within(CaseRun run, String id, String rule, double value, String what) throws IOException {
        var limit = limit(run, id, rule);
        run.measure(rule, rounded(value));
        // a comparison that is false for NaN too
        run.expect(rule, value <= limit, String.format(Locale.ROOT, "%.2f %s, more than %.2f", value, what, limit));
    }

    /**
     * States the rules of a curve against the reference encoder and against the recorded curve, by the size needed for
     * the same quality.
     *
     * @param run the run
     * @param id the id of the case
     * @param ours the curve of Smalt's encoder
     * @param reference the curve of the reference encoder
     * @param metrics the names of the metrics
     */
    static void rates(CaseRun run, String id, Curve ours, Curve reference, String... metrics) throws IOException {
        measure(run, ours, reference, List.of(metrics));
        // the comparison leaves out a point that is worse than a smaller one, so it has to be stated here
        var fall = 0.0;
        for (var metric = 0; metric < metrics.length; metric++) {
            fall = Math.max(fall, ours.fall(metric));
            run.measure("common." + metrics[metric], rounded(ours.common(reference, metric)));
        }
        within(run, id, "order", fall, "lower is the quality of a larger file, in the unit of the metric");
        for (var metric = 0; metric < metrics.length; metric++) {
            within(run, id, "gap." + metrics[metric], ours.bdRate(reference, metric),
                    "% larger than the reference at equal " + metrics[metric]);
        }
        var before = recorded(run, id, List.of(metrics));
        for (var metric = 0; before != null && metric < metrics.length; metric++) {
            within(run, id, "loss." + metrics[metric], ours.bdRate(before, metric),
                    "% larger than recorded at equal " + metrics[metric]);
        }
    }

    /**
     * States the same rules by the quality reached at the same size, for metrics whose curves are too flat
     * to be read the other way.
     *
     * @param run the run
     * @param id the id of the case
     * @param ours the curve of Smalt's encoder
     * @param reference the curve of the reference encoder
     * @param metrics the names of the metrics
     * @param caps for each metric the quality beyond which the gap to the reference does not count
     */
    static void qualities(CaseRun run, String id, Curve ours, Curve reference, List<String> metrics, double... caps)
            throws IOException {
        measure(run, ours, reference, metrics);
        for (var metric = 0; metric < metrics.size(); metric++) {
            within(run, id, "gap." + metrics.get(metric), -ours.capped(caps).bdQuality(reference.capped(caps), metric),
                    "worse than the reference in " + metrics.get(metric) + " at equal size");
        }
        var before = recorded(run, id, metrics);
        for (var metric = 0; before != null && metric < metrics.size(); metric++) {
            within(run, id, "loss." + metrics.get(metric), -ours.bdQuality(before, metric),
                    "worse than recorded in " + metrics.get(metric) + " at equal size");
        }
    }

    /**
     * States that the outcome of a rate control is no worse than recorded: neither the size nor the quality of a part.
     *
     * @param run the run
     * @param id the id of the case
     * @param ours the size and the quality of each part
     * @param parts the names of the parts
     * @param gaps the gap of each part to the reference encoder, for the record
     */
    static void unchanged(CaseRun run, String id, Curve.Point ours, List<String> parts, List<Double> gaps)
            throws IOException {
        run.measure("metrics", parts);
        run.measure("points", table(new Curve(List.of(ours))));
        for (var part = 0; part < parts.size(); part++) {
            run.measure("gap." + parts.get(part), gaps.get(part));
        }
        var before = recorded(run, id, parts);
        if (before == null) {
            return;
        }
        var point = before.points().getFirst();
        within(run, id, "loss.size", 100 * Math.abs(ours.size() / point.size() - 1), "% off the recorded size");
        var worst = 0.0;
        for (var part = 0; part < parts.size(); part++) {
            worst = Math.max(worst, point.quality().get(part) - ours.quality().get(part));
        }
        within(run, id, "loss.part", worst, "dB worse than recorded in one part");
    }

    /**
     * States that no frame is ruined, which a mean hides: that the worst is not much farther below the mean than the
     * worst of the reference encoder, nor than recorded. Comes after the rules of the curve.
     *
     * @param run the run
     * @param id the id of the case
     * @param ours how far the worst frame is below the mean, in dB
     * @param theirs the same of the reference encoder
     */
    static void dips(CaseRun run, String id, double ours, double theirs) throws IOException {
        run.measure("dips", List.of(rounded(ours), rounded(theirs)));
        within(run, id, "dip", ours - theirs, "dB farther below the mean than the reference's is the worst frame");
        var before = DIPS.get(id);
        // a case without a row broke the rule "recorded" already
        if (before != null) {
            within(run, id, "loss.dip", ours - before, "dB farther below the mean than recorded is the worst frame");
        }
    }

    private static void measure(CaseRun run, Curve ours, Curve reference, List<String> metrics) {
        run.measure("metrics", metrics);
        run.measure("points", table(ours));
        run.measure("reference", table(reference));
    }

    private static List<List<Double>> table(Curve curve) {
        return curve.points().stream().map(point -> {
            var row = new ArrayList<Double>();
            row.add(point.size());
            point.quality().forEach(value -> row.add(rounded(value)));
            return List.copyOf(row);
        }).toList();
    }

    private static double rounded(double value) {
        // the report has no form for an infinite value
        return Double.isFinite(value) ? Math.round(value * 1e4) / 1e4 : Math.copySign(1e9, value);
    }

    /** Returns the recorded curve of a case; a case without one of these metrics breaks the rule {@code recorded}. */
    private static synchronized Curve recorded(CaseRun run, String id, List<String> metrics) throws IOException {
        if (recorded == null) {
            var curves = new LinkedHashMap<String, Curve>();
            for (var row : rows("quality.tsv", 5)) {
                var points = new ArrayList<Curve.Point>();
                for (var point : row[3].split(" ")) {
                    var values = Arrays.stream(point.split(":")).map(Double::valueOf).toList();
                    points.add(new Curve.Point(values.getFirst(), values.subList(1, values.size())));
                }
                if (!row[4].equals("-")) {
                    DIPS.put(row[0], Double.parseDouble(row[4]));
                }
                if (curves.put(row[0] + " " + row[1], new Curve(points)) != null) {
                    throw new IllegalStateException("quality.tsv has two rows for " + row[0]);
                }
            }
            recorded = curves;
        }
        var curve = recorded.get(id + " " + String.join(",", metrics));
        run.expect("recorded", curve != null, "quality.tsv has no row for the case and these metrics: see README.md");
        return curve;
    }

    private static List<String[]> rows(String name, int columns) throws IOException {
        var rows = new ArrayList<String[]>();
        for (var line : Files.readAllLines(directory().resolve(name))) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            var fields = line.split("\t", -1);
            if (fields.length != columns) {
                throw new IllegalStateException(name + ": expected " + columns + " columns: " + line);
            }
            rows.add(fields);
        }
        return rows;
    }

    private static Path directory() {
        for (var root = Path.of("").toAbsolutePath(); root != null; root = root.getParent()) {
            var directory = root.resolve("tools").resolve("harness");
            if (Files.isRegularFile(directory.resolve("quality-limits.tsv"))) {
                return directory;
            }
        }
        throw new IllegalStateException("tools/harness not found above " + Path.of("").toAbsolutePath());
    }
}

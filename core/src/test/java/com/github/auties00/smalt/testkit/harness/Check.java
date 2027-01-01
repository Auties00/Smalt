package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.opentest4j.TestAbortedException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * A check of the harness: a rule run over a table of cases, one dynamic test and one line of the report for each.
 *
 * <p>The class of a check carries the tags {@code harness} and {@code harness-<check>}, which select it; normal builds
 * leave the tag {@code harness} out. Every test of the class is a {@code @TestFactory} that returns {@link #cases}, so
 * that every case is reported and takes part in the sharding:
 * <ul>
 *   <li>{@code smalt.harness.shard}, {@code <k>/<n>} with {@code k} from 1, runs one of {@code n} parts, which together
 *       hold every case once;</li>
 *   <li>{@code smalt.harness.case}, a regular expression, runs the cases whose id it is found in.</li>
 * </ul>
 * The report is {@code target/harness/<check>-<process id>.jsonl} of the module, one object for each case that ran,
 * after one with the ids of the {@code planned} cases of each test and how many cases it has without a filter.
 */
public final class Check {
    /** The tag of every check. */
    public static final String TAG = "harness";

    /** The body of a check: judges one input. */
    @FunctionalInterface
    public interface Body<T> {
        /**
         * Judges an input.
         *
         * @param input the input
         * @param run where the body states its rules and what it measured
         */
        void run(T input, CaseRun run) throws Exception;
    }

    private final String name;

    private Check(String name) {
        this.name = name;
    }

    /**
     * Returns the check a test class belongs to, by its {@code harness-<check>} tag.
     *
     * @param type the test class
     * @return the check
     * @throws IllegalStateException if the class does not carry both tags
     */
    public static Check of(Class<?> type) {
        var tags = Arrays.stream(type.getAnnotationsByType(Tag.class)).map(Tag::value).toList();
        var names = tags.stream().filter(tag -> tag.startsWith(TAG + "-")).toList();
        if (!tags.contains(TAG) || names.size() != 1) {
            throw new IllegalStateException(type + " needs the tags " + TAG + " and " + TAG + "-<check>, not " + tags);
        }
        return new Check(names.getFirst().substring(TAG.length() + 1));
    }

    /** {@return the name of the check} */
    public String name() {
        return name;
    }

    /**
     * Returns the tests of an operation over its cases, those of this shard.
     *
     * @param operation the operation the check looks at, the first part of every case id, for example {@code seek}
     * @param cases the cases, of distinct ids
     * @param body the body, run once for each case
     * @param <T> the type of the inputs
     * @return the tests
     */
    public <T> Stream<DynamicTest> cases(String operation, List<Case<T>> cases, Body<T> body) throws IOException {
        var differences = Differences.committed();
        var selected = select(operation, cases, Skip.setting("smalt.harness.shard", "SMALT_HARNESS_SHARD"),
                Skip.setting("smalt.harness.case", "SMALT_HARNESS_CASE"));
        // written first, so that a case whose JVM dies before it ends is missed
        write(report(), Json.write(Map.of("check", name, "of", cases.size(), "planned", selected.stream().map(input -> id(
                operation, input)).toList())) + "\n");
        return selected.stream()
                .map(input -> DynamicTest.dynamicTest(id(operation, input),
                        () -> run(id(operation, input), input, body, differences, report())));
    }

    static String id(String operation, Case<?> input) {
        return operation + ":" + input.format() + "/" + input.name();
    }

    /** Returns the cases of a shard, spread by their rank among the sorted ids, in whatever order they are listed. */
    <T> List<Case<T>> select(String operation, List<Case<T>> cases, String shard, String filter) {
        var part = 0;
        var parts = 1;
        if (!shard.isBlank()) {
            var fields = shard.split("/");
            part = Integer.parseInt(fields[0]) - 1;
            parts = Integer.parseInt(fields[1]);
            if (part < 0 || part >= parts) {
                throw new IllegalArgumentException("smalt.harness.shard is not <k>/<n>: " + shard);
            }
        }
        var crc = new CRC32();
        crc.update((name + ":" + operation).getBytes(StandardCharsets.UTF_8));
        var start = crc.getValue() % parts;
        var sorted = cases.stream().sorted(Comparator.comparing(input -> id(operation, input))).toList();
        var ids = new HashSet<String>();
        var selected = new ArrayList<Case<T>>();
        var pattern = Pattern.compile(filter);
        for (var i = 0; i < sorted.size(); i++) {
            var id = id(operation, sorted.get(i));
            if (!ids.add(id)) {
                throw new IllegalStateException("two cases have the id " + id);
            }
            if ((start + i) % parts == part && pattern.matcher(id).find()) {
                selected.add(sorted.get(i));
            }
        }
        return selected;
    }

    /** Runs a case, writes its line of the report and ends the test as its verdict says. */
    <T> void run(String id, Case<T> input, Body<T> body, List<Differences.Difference> differences, Path report)
            throws Exception {
        var run = new CaseRun(name, id, differences);
        Throwable failure = null;
        try {
            body.run(input.input(), run);
            run.requireRules();
            if (run.looked() == 0) {
                throw Skip.now(CaseRun.HOLLOW, "no judge and no stated value looked at a result");
            }
        } catch (TestAbortedException skipped) {
            // a rule that was broken before the case gave up stays broken
            if (run.verdict() != Verdict.FAIL) {
                failure = skipped;
                run.end(Skip.reasonOf(skipped.getMessage()) != null ? Verdict.SKIP : Verdict.ERROR, skipped);
            }
        } catch (Throwable broken) {
            failure = broken;
            run.end(Verdict.ERROR, broken);
        }
        var line = new LinkedHashMap<String, Object>();
        line.put("check", name);
        line.put("input", id);
        line.put("format", input.format());
        line.put("module", Path.of("").toAbsolutePath().getFileName().toString());
        line.putAll(run.result());
        write(report, Json.write(line) + "\n");
        if (failure instanceof Exception exception) {
            if (run.verdict() == Verdict.ERROR && exception instanceof TestAbortedException) {
                throw new AssertionError("skipped without a reason id", exception);
            }
            throw exception;
        }
        if (failure != null) {
            throw (Error) failure;
        }
        if (run.verdict() == Verdict.FAIL) {
            throw new AssertionError(run.failures());
        }
    }

    private Path report() throws IOException {
        return Files.createDirectories(Path.of("target", "harness"))
                .resolve(name + "-" + ProcessHandle.current().pid() + ".jsonl");
    }

    private static synchronized void write(Path report, String line) throws IOException {
        Files.writeString(report, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}

package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.testkit.harness.Rules;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.Skip;
import org.opentest4j.TestAbortedException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Runs descriptions: for the fuzzer, for the replay of saved ones and for the check of the harness.
 *
 * <p>The rules that need no outside tool hold for every input. Outside tools are asked about one input in {@link
 * #SAMPLE}, about every input that reached code no earlier one did, and about every input that broke a rule.
 */
public final class Structured {
    /** One input in how many is judged by outside tools whatever it does. */
    private static final int SAMPLE = 16;

    private static KnownBugs known;

    private Structured() {
        throw new AssertionError();
    }

    static synchronized KnownBugs known() throws IOException {
        if (known == null) {
            known = KnownBugs.committed();
        }
        return known;
    }

    /** What the outside tools are asked about an input for. */
    enum Reason {
        SAMPLE, NEW_CODE, SUSPICIOUS
    }

    /** A failure no row of the known bugs covers. */
    static final class Finding extends AssertionError {
        Finding(Trial.Failure failure, Description description) {
            this(List.of(failure), description);
        }

        /** Names every failure of the input, so that the first one hides none of the others. */
        Finding(List<Trial.Failure> failures, Description description) {
            super(failures.stream().map(failure -> failure.signature() + "\n" + failure.message() + "\n").collect(
                    Collectors.joining()) + description, null);
            var failure = failures.getFirst();
            // Jazzer tells two findings apart by their stack traces
            setStackTrace(new StackTraceElement[]{new StackTraceElement("com.github.auties00.smalt.harness.structured."
                    + "Signature", failure.signature().replaceAll("[^A-Za-z0-9_.@|()+#-]", "_"), "Structured.java", 1)});
        }
    }

    /** Runs a description once. */
    static Trial run(Description description, boolean asks) throws Exception {
        var trial = new Trial(asks, description.toString());
        try {
            description.domain().body().run(description, trial);
        } catch (TestAbortedException missing) {
            // outside the steps, where the files of the other tools are made; Jazzer would go on without a word
            if (Skip.reasonOf(missing.getMessage()) == null) {
                throw new AssertionError("skipped without a reason", missing);
            }
            trial.missed(missing.getMessage());
        }
        if (trial.hollow() && trial.skips().isEmpty()) {
            trial.missed(Rules.hollow());
        }
        return trial;
    }

    /**
     * Runs an input of the fuzzer, or replays the text of a saved description ({@code replay}).
     *
     * @param domain the name of the domain
     * @param data the input
     */
    public static void fuzz(String domain, byte[] data) throws Exception {
        var run = Fuzz.start("structured " + domain);
        if (Description.isText(data)) {
            replay(new String(data, StandardCharsets.UTF_8));
            return;
        }
        var description = Description.decode(Domain.named(domain), data);
        var statistics = Statistics.of(domain);
        var sampled = Math.floorMod(description.hashCode() * 31 + 7, SAMPLE) == 0;
        var start = System.nanoTime();
        var trial = run(description, sampled);
        statistics.ran(trial, System.nanoTime() - start);
        var reason = sampled ? Reason.SAMPLE : NewCode.reached() ? Reason.NEW_CODE
                : trial.failures().isEmpty() ? null : Reason.SUSPICIOUS;
        if (sampled) {
            NewCode.reached();
        } else if (reason != null) {
            start = System.nanoTime();
            var judged = run(description, true);
            statistics.judgedAgain(System.nanoTime() - start);
            for (var failure : trial.failures()) {
                if (judged.signatures().contains(failure.signature())) {
                    continue;
                }
                if (!judged.skips().isEmpty() || comes(failure)) {
                    // the step may be one that a missing tool ended this time, or the bug one that comes and goes
                    judged.add(failure);
                } else {
                    throw new Finding(new Trial.Failure("again/not-repeatable/" + failure.signature(),
                            "a second run of the same description does not fail: " + failure.message()), description);
                }
            }
            trial = judged;
        }
        if (reason != null) {
            statistics.judged(reason, trial);
        }
        if (trial.hollow()) {
            statistics.hollow(trial);
        }
        for (var step = 0; step < trial.steps(); step++) {
            run.step("step", () -> {
            });
            run.output();
        }
        report(description, trial, statistics);
    }

    /** Whether a failure is a known one of decoding with several threads, which need not come twice (H14). */
    static boolean comes(Trial.Failure failure) throws IOException {
        return failure.signature().contains("/threads/") && known().find(failure).isPresent();
    }

    private static void report(Description description, Trial trial, Statistics statistics) throws IOException {
        var known = known();
        var unknown = new ArrayList<Trial.Failure>();
        for (var failure : trial.failures()) {
            var row = known.find(failure);
            if (row.isPresent()) {
                statistics.known(row.get(), failure, description);
            } else {
                unknown.add(failure);
            }
        }
        statistics.write(!unknown.isEmpty());
        if (!unknown.isEmpty()) {
            throw new Finding(unknown, description);
        }
    }

    /** Begins the line of a saved description that names a judge without a word on it. */
    static final String WITHOUT = "# without ";

    /** Begins such a line, {@code # until <id> without <reason>}, where a known bug keeps the judge from its word. */
    static final String UNTIL = "# until ";

    /**
     * Replays a saved description, with the outside tools.
     *
     * @param text the text of the description, in whose comments {@code # <id> <signature>} names each failure of a
     *        known bug it has, and {@code # without <reason>} each judge that has no word on it, or
     *        {@code # until <id> without <reason>} where that bug is the cause
     * @throws org.opentest4j.TestAbortedException if it still fails, and only with bugs that are known, or if a tool is
     *         missing: it did not pass
     * @throws AssertionError if it fails in another way, no longer fails with a bug that is still listed as known, or
     *         is no longer judged by a tool that judged it when it was saved
     */
    static void replay(String text) throws Exception {
        var description = Description.parse(text);
        var trial = run(description, true);
        var met = new LinkedHashMap<String, String>();
        var ids = known().rows().stream().map(KnownBugs.Known::id).collect(Collectors.toSet());
        var unknown = new ArrayList<Trial.Failure>();
        for (var failure : trial.failures()) {
            known().find(failure).ifPresentOrElse(row -> met.put(row.id(), failure.signature()),
                    () -> unknown.add(failure));
        }
        if (!unknown.isEmpty()) {
            throw new Finding(unknown, description);
        }
        var made = (String) trial.facts().get("made");
        saved(text, trial.failures(), made);
        looked(text, trial.rules(), trial.looked(), made);
        judged(text, trial.skips(), met.keySet());
        for (var line : text.lines().toList()) {
            var words = line.split(" ", 3);
            // a message may start like an id, "4 of 5: ...", but not go on with a step
            if (words.length == 3 && words[0].equals("#") && ids.contains(words[1]) && words[2].matches("[a-z0-9.-]+/.*")
                    && !words[2].contains("/threads/") && !trial.signatures().contains(words[2])) {
                if (!same(text, made)) {
                    throw Skip.now("input:other-file", "the tools of this machine made another file, which does not fail with "
                            + words[1]);
                }
                throw new AssertionError("this no longer fails with " + words[1] + " " + words[2] + ": once it is fixed,"
                        + " its row goes from tools/fuzz/structured-known.tsv");
            }
        }
        if (!met.isEmpty()) {
            throw Skip.now("input:known-bug", met + (same(text, made) ? "" : ", numbers not compared: another build of a tool made"
                    + " another file, " + made));
        }
        if (!trial.skips().isEmpty()) {
            throw skipped(trial.skips().iterator().next());
        }
    }

    /**
     * States that a description fails as it did when it was saved, and in no other way: a known bug that it did not have then
     * is a new failure of it, and so is one that says something else now, or once more the same. One of several threads comes
     * and goes, and says something else each time, but only where it was seen before.
     *
     * @param text the text of the description, each failure a line {@code # <id> <signature>} and one of its message
     * @param failures the failures that it has now
     * @param made the hash of what other programs made for it, or {@code null}
     */
    static void saved(String text, List<Trial.Failure> failures, String made) {
        var same = same(text, made);
        var lines = text.lines().toList();
        var before = new ArrayList<Map.Entry<String, String>>();
        for (var index = 0; index < lines.size(); index++) {
            var words = lines.get(index).split(" ", 3);
            if (words.length == 3 && words[0].equals("#") && words[2].matches("[a-z0-9.{},-]+/.*") && index + 1 < lines.size()
                    && !lines.get(index).startsWith(WITHOUT) && !lines.get(index).startsWith(UNTIL)) {
                before.add(Map.entry(words[2], lines.get(index + 1).replaceFirst("^# ?", "")));
                index++;
            }
        }
        for (var failure : failures) {
            var message = failure.message().lines().findFirst().orElse("");
            var there = before.stream().filter(entry -> entry.getKey().equals(failure.signature())).toList();
            if (there.isEmpty()) {
                throw new AssertionError("a known bug that this input did not have: " + failure.signature() + ": " + message);
            }
            if (failure.signature().contains("/threads/")) {
                continue;
            }
            var equal = there.stream().filter(entry -> says(entry.getValue(), same).equals(says(message, same))).findFirst();
            if (equal.isEmpty()) {
                throw new AssertionError("a known bug says something else here: " + failure.signature() + ": " + message
                        + ", before: " + there.getFirst().getValue());
            }
            before.remove(equal.get());
        }
    }

    /** Begins the line that says how many rules had a word on a description when it was saved, and how often. */
    static final String LOOKED = "# looked ";

    /**
     * States that as much is looked at as when the description was saved. What looks at less may pass for having lost a check.
     *
     * @param text the text of the description, with the line {@code # looked <rules> <times>}
     * @param rules the rules with a word on it now
     * @param times how often they had one
     * @param made the hash of what other programs made for it, or {@code null}
     */
    static void looked(String text, int rules, int times, String made) {
        for (var line : text.lines().filter(found -> found.startsWith(LOOKED)).toList()) {
            var counts = line.substring(LOOKED.length()).split(" ");
            // the random seeks follow from the bytes of a file, and how many packets each of them meets
            var slack = same(text, made) ? 0 : 2;
            if (rules < Integer.parseInt(counts[0]) || times < Integer.parseInt(counts[1]) - slack) {
                throw new AssertionError("less is looked at: " + rules + " rules, " + times + " times, before " + counts[0]
                        + " and " + counts[1]);
            }
        }
    }

    /** Begins the line with the hash of the file that another program made when the description was saved. */
    static final String MADE = "# made ";

    /** Whether the input is the one that was saved: Smalt alone made it, or the other program made the same file. */
    private static boolean same(String text, String made) {
        return made == null || text.lines().anyMatch((MADE + made)::equals);
    }

    /**
     * Returns what two messages are compared by. The offsets, sizes and times in a file that another build of ffmpeg or
     * mkvmerge made are others, and nothing else of the message may be; of the same file the numbers count too, but for the
     * digits of a measured one behind the sixth, which depend on the processor.
     */
    private static String says(String message, boolean same) {
        return same ? message.strip().replaceAll("\\b(offset|every byte below) \\d+(?![\\d.])", "$1 #")
                .replaceAll("^\\d+, more than the budget of \\d+(?= .*\\d % of the file\\)$)", "#, more than the budget of #").replaceAll("(\\.\\d{6})\\d+", "$1") : message.strip().replaceAll("-?\\d+(\\.\\d+)?(E-?\\d+)?", "#");
    }

    /** Skips with a message that a skip gave before. */
    private static TestAbortedException skipped(String message) {
        return Skip.now(Skip.reasonOf(message), message.substring(message.indexOf(']') + 1).strip());
    }

    /**
     * States that every judge has a word on a saved description that had one when it was saved, and that one which is
     * missing because of a bug is only missing as long as the bug is there.
     *
     * @param text the text of the description
     * @param skips the reasons of the judges without a word
     * @param met the ids of the known bugs that it shows
     */
    static void judged(String text, Set<String> skips, Set<String> met) {
        for (var missing : skips) {
            if (!missing.startsWith("[input:")) {
                // the reason of the tool that is missing
                throw skipped(missing);
            }
            if (text.lines().noneMatch(line -> line.equals(WITHOUT + missing) || line.endsWith(" " + WITHOUT.substring(2)
                    + missing) && line.startsWith(UNTIL) && met.contains(line.split(" ")[2]))) {
                throw new AssertionError("a judge fell away: " + missing);
            }
        }
        for (var line : text.lines().toList()) {
            if ((line.startsWith(WITHOUT) || line.startsWith(UNTIL)) && skips.stream().noneMatch(line::endsWith)) {
                throw new AssertionError("this judge has a word again, so its line goes: " + line);
            }
        }
    }

    /** {@return the names of the domains, each of which is a fuzz target} */
    public static List<String> domains() {
        return Domain.all().stream().map(Domain::name).toList();
    }
}

package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.testkit.Skip;
import com.github.auties00.smalt.testkit.fuzz.Fuzz;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Rules;
import java.util.regex.Pattern;
import org.opentest4j.TestAbortedException;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;

/** One run of a description: the steps that ran, the rules that do not hold and the outside tools that answered. */
final class Trial {
    private static final String SMALT = "com.github.auties00.smalt.";

    /** What follows the name of an operation that had nothing to do. */
    static final String IDLE = " idle";

    /** The most characters of a message that become part of a signature. */
    private static final int WORDS = 90;

    /**
     * A rule that does not hold.
     *
     * @param signature what tells one bug from another: the step, the rule, the format and what is special about the
     *        input, {@code <step>/<rule>/<container>/<codec>/<traits>}, without numbers
     * @param message what was expected and what was found
     */
    record Failure(String signature, String message) {
    }

    /** The body of a step. */
    @FunctionalInterface
    interface Step {
        void run(CaseRun run) throws Exception;
    }

    private final boolean asks;
    private final int description;
    private final List<Failure> failures = new ArrayList<>();
    private final Set<String> judges = new TreeSet<>();
    private final Set<String> differences = new TreeSet<>();
    private final Set<String> skips = new LinkedHashSet<>();
    private final Set<String> traits = new TreeSet<>();
    private final Map<String, Integer> operations = new TreeMap<>();
    private final Map<String, String> disagreements = new TreeMap<>();
    private final Map<String, Integer> checks = new TreeMap<>();
    private final Set<String> leftOut = new TreeSet<>();
    private final Set<String> compared = new TreeSet<>();
    private final Map<String, Integer> ran = new TreeMap<>();
    private final Map<String, Integer> excused = new TreeMap<>();
    private final Map<String, Object> facts = new TreeMap<>();
    private int rules;
    private int looked;
    private int steps;

    /**
     * Starts a run.
     *
     * @param asks whether outside tools are asked
     * @param description the text of the input, which chooses where its files are sought
     */
    Trial(boolean asks, String description) {
        this.asks = asks;
        this.description = description.hashCode();
    }

    boolean asks() {
        return asks;
    }

    /** Names something special about the input, which becomes part of the signatures from here on. */
    void trait(boolean holds, String name) {
        if (holds) {
            traits.add(name);
        }
    }

    /**
     * Runs a step. Whatever it throws is a rule that does not hold, except the question to an outside tool that a run
     * without them does not ask, and a tool that is missing. The steps after it run all the same, so that a bug does
     * not hide the next one.
     *
     * @param name the name of the step
     * @param format the container and the codec
     * @param step the body
     * @return whether it ran to its end
     */
    boolean step(String name, String format, Step step) throws IOException, InterruptedException {
        return step(name, format, "structured", name + ":" + format + "/" + String.join("+", traits), step);
    }

    /**
     * Runs a step whose rules belong to another check, so that the legitimate differences of that check count here too.
     *
     * @param check the check
     * @param id the id its case for this input would have
     */
    boolean step(String name, String format, String check, String id, Step step) throws IOException,
            InterruptedException {
        steps++;
        // the traits that are known when a step starts are those that can have caused what it finds
        var suffix = "/" + format + "/" + (traits.isEmpty() ? "plain" : String.join("+", traits));
        var run = Rules.start(check, id, asks);
        var ended = false;
        try {
            step.run(run);
            ended = true;
        } catch (InterruptedException interrupted) {
            throw interrupted;
        } catch (TestAbortedException missing) {
            // no reason id: a broken assumption somewhere, which nobody asked for
            if (Skip.reasonOf(missing.getMessage()) == null) {
                failures.add(new Failure(name + "/skipped" + suffix, missing.toString()));
            }
            skips.add(missing.getMessage());
        } catch (Throwable thrown) {
            if (!Rules.unasked(thrown)) {
                failures.add(new Failure(name + "/" + thrown(thrown) + suffix, text(thrown)));
            }
        }
        for (var broken : Rules.broken(run)) {
            // the third packet or stream that differs is no other bug than the second
            failures.add(new Failure(name + "/" + broken.rule().replaceAll("(?<=/)\\d+(?=/|$)", "#") + suffix,
                    broken.message()));
        }
        Rules.measures(run).forEach((measure, value) -> {
            // the checks measure where ffprobe stands alone against Smalt and MP4Box
            if (measure.startsWith("ffprobe-alone.")) {
                disagreements.put(measure + suffix, String.valueOf(value));
            }
        });
        Rules.compared(run).forEach((rule, tools) -> compared.add(String.join("\t", name, format, rule.replaceAll(
                "\\d+", "#"), String.join("+", tools))));
        Rules.times(run).forEach((rule, times) -> ran.merge(String.join("\t", name, format, rule.replaceAll("\\d+", "#")), times,
                Integer::sum));
        judges.addAll(Rules.judges(run));
        differences.addAll(Rules.differences(run));
        Rules.excused(run).forEach(rule -> excused.merge(String.join("\t", name, format, rule.replaceAll("\\d+(?=.*\t)", "#")), 1, Integer::sum));
        rules += Rules.stated(run);
        looked += Rules.looked(run);
        return ended;
    }

    /**
     * Runs a target of the fuzzers as a step that goes on after a failure, so that none hides another.
     *
     * @param accepted whether every step of the target has to accept the input
     */
    void target(String name, String format, boolean accepted, Fuzz.Target target) throws IOException,
            InterruptedException {
        var found = new ArrayList<Throwable>();
        step(name, format, run -> {
            // the same places in whatever file Smalt writes for this input
            var ended = Fuzz.all(target, found, new SplittableRandom(31L * description + (name + "/" + format).hashCode()).nextLong());
            if (!accepted) {
                run.reached("accepted");
                return;
            }
            run.expect("accepted", ended == null || !found.isEmpty() || ended.fullyAccepted(), ended + "");
        });
        Fuzz.last().ifPresent(run -> {
            run.checks().forEach((check, times) -> {
                compared.add(String.join("\t", name, format, "check " + check, ""));
                checks.merge(name + ": " + check, times, Integer::sum);
                ran.merge(String.join("\t", name, format, "check " + check), times, Integer::sum);
                looked += times;
            });
            if (accepted) {
                run.refused().forEach((what, how) -> refused(what, format, how));
            }
            run.leftOut().forEach(way -> leftOut.add(name + ": " + way));
        });
        for (var thrown : found) {
            step(name, format, run -> {
                if (thrown instanceof Error error) {
                    throw error;
                }
                throw (Exception) thrown;
            });
        }
    }

    /** Records that the checks of a step did not run on this input, so that the counts say it. */
    void without(String name, String reason) {
        leftOut.add(name + ": " + reason);
    }

    /** {@return how often each check of the files ran, by its step and its name} */
    Map<String, Integer> checks() {
        return checks;
    }

    /**
     * {@return what was compared, for the table of all inputs: the step, the format, the rule and the outside tools that
     * had answered by then, with a tab between them}
     */
    Set<String> compared() {
        return compared;
    }

    /** {@return how often each rule and check of {@link #compared} ran, by the step, the format and its name} */
    Map<String, Integer> ran() {
        return ran;
    }

    /**
     * Records that Smalt says that it does not support something of a whole file, by an exception or by a method that says
     * no. A refusal that the documentation does not name, and so {@code tools/fuzz/structured-refusals.tsv} neither, fails.
     */
    void refused(String what, String format, String how) {
        var refusal = what + " by " + how;
        compared.add(String.join("\t", "refused", format, refusal, ""));
        if (Refusals.DOCUMENTED.stream().noneMatch(one -> one.matcher(format + "\t" + refusal).matches())) {
            failures.add(new Failure("supported/" + refusal.replace(' ', '-') + "/" + format + "/" + (traits.isEmpty()
                    ? "plain" : String.join("+", traits)), "Smalt does not support to " + what + " here, says " + how
                    + ", which its documentation does not name"));
        }
    }

    /** What the documentation says that Smalt does not do: a container and a refusal, with a tab between them. */
    private static final class Refusals {
        private static final List<Pattern> DOCUMENTED = new ArrayList<>();

        static {
            try {
                for (var line : Files.readAllLines(KnownBugs.root().resolve("tools/fuzz/structured-refusals.tsv"))) {
                    if (!line.isBlank() && !line.startsWith("#")) {
                        // * is any text, [!p] a letter that is not one of these
                        DOCUMENTED.add(Pattern.compile(line.substring(0, line.lastIndexOf('\t')).replace("*", ".*").replace("[!",
                                "[^")));
                    }
                }
            } catch (IOException missing) {
                throw new java.io.UncheckedIOException(missing);
            }
        }
    }

    /** States what the input is, for the table of all inputs. */
    void fact(String name, Object value) {
        facts.put(name, value);
    }

    /**
     * Notes what other programs made for the input, before Smalt wrote anything of it: it differs between builds of such a
     * program, and the numbers in a message with it. A file that Smalt wrote has no place here, since a change of its writer
     * would then look like another build.
     */
    void made(List<java.nio.file.Path> files) throws java.io.IOException {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            for (var file : files) {
                digest.update(java.nio.file.Files.readAllBytes(file));
            }
            fact("made", java.util.HexFormat.of().formatHex(digest.digest(), 0, 6));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** {@return what the input is} */
    Map<String, Object> facts() {
        return facts;
    }

    /** {@return the checks of the files that did not run, each with its reason} */
    Set<String> leftOut() {
        return leftOut;
    }

    /** Adds a failure that an earlier run of the same description had and this one could not have. */
    void add(Failure failure) {
        failures.add(failure);
    }

    /** Records that two judges do not agree: no failure of Smalt, and shown on the page of every run. */
    void disagree(String signature, String message) {
        disagreements.put(signature, message);
    }

    /** {@return where judges do not agree, and what they say} */
    Map<String, String> disagreements() {
        return disagreements;
    }

    /** Counts an operation, and whether the file left it anything to do. */
    void operation(String name, boolean ran) {
        operations.merge(name + (ran ? "" : IDLE), 1, Integer::sum);
    }

    /** Records that something did not run, and why; the message starts with a reason id of {@link Skip}. */
    void missed(String reason) {
        skips.add(reason);
    }

    private static String text(Throwable thrown) {
        var text = new StringBuilder(thrown.toString());
        var frames = 0;
        for (var frame : thrown.getStackTrace()) {
            if (frame.getClassName().startsWith(SMALT) && frames++ < 6) {
                text.append("\n    at ").append(frame);
            }
        }
        if (thrown.getCause() != null) {
            text.append("\n  caused by ").append(text(thrown.getCause()));
        }
        return text.toString();
    }

    /**
     * Names a throwable without anything that changes from one input to the next: a check of the test kit by its words,
     * a failure of Smalt by its type and the method that threw it.
     */
    private static String thrown(Throwable thrown) {
        var cause = thrown;
        while (cause instanceof AssertionError && cause.getCause() != null) {
            cause = cause.getCause();
        }
        var frame = "";
        for (var element : cause.getStackTrace()) {
            var name = element.getClassName();
            if (name.startsWith(SMALT) && !name.contains(".testkit.") && !name.contains(".harness.")
                    && !name.contains(".property.") && !name.contains(".internal.check.")) {
                frame = name.substring(name.lastIndexOf('.') + 1) + "." + element.getMethodName();
                break;
            }
        }
        var words = String.valueOf(thrown.getMessage()).replaceAll("\\R.*", "")
                // the name of a file is another one on every machine
                .replaceAll("crc=\\w+", "crc").replaceAll("\\S*[/\\\\]\\S*[/\\\\]\\S*", "<file>")
                .replaceAll("-?\\d+(\\.\\d+)?", "#")
                .replace('/', '|').replaceAll("[^ -~]", "?");
        words = words.substring(0, Math.min(words.length(), WORDS)).strip();
        if (cause instanceof AssertionError || frame.isEmpty()) {
            return "wrong(" + (cause instanceof AssertionError ? "" : cause.getClass().getSimpleName() + " ") + words
                    + ")";
        }
        var kind = cause instanceof MediaException || cause instanceof IOException ? "refused" : "throws";
        return kind + "(" + cause.getClass().getSimpleName() + "@" + frame + ")";
    }

    /** {@return whether nothing compared a result of this input with a judge or a stated value: it counts as not run} */
    boolean hollow() {
        return looked == 0 && failures.isEmpty();
    }

    /** {@return the rules and the checks of files that looked at a result} */
    int looked() {
        return looked;
    }

    List<Failure> failures() {
        return List.copyOf(failures);
    }

    Set<String> signatures() {
        var signatures = new LinkedHashSet<String>();
        failures.forEach(failure -> signatures.add(failure.signature()));
        return signatures;
    }

    Set<String> judges() {
        return judges;
    }

    Set<String> differences() {
        return differences;
    }

    /** {@return how often each rule did not hold for a legitimate difference, by the step, the format, its name and the difference} */
    Map<String, Integer> excused() {
        return excused;
    }

    /** {@return the reasons for which steps did not run} */
    Set<String> skips() {
        return skips;
    }

    /** {@return how often each operation ran, with {@link #IDLE} behind the name where it had nothing to do} */
    Map<String, Integer> operations() {
        return operations;
    }

    int rules() {
        return rules;
    }

    int steps() {
        return steps;
    }
}

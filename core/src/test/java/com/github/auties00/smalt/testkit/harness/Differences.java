package com.github.auties00.smalt.testkit.harness;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The committed list of legitimate differences, {@code tools/harness/differences.tsv}: where a check's rule does not
 * hold for a reason that is not a bug. The columns are the id, the check, the rule, the case, the reason and whether
 * the owner approved it ({@code yes} or {@code no}). The case is a case id in which {@code *} stands for any text.
 *
 * <p>A seventh column, the {@link Ceiling}, bounds what the reason explains: a value beyond it fails. An entry
 * for a rule stated with {@link CaseRun#atMost} should have one; a run names those without.
 *
 * <p>A difference turns a broken rule into the verdict {@link Verdict#DIFFERENCE}, which does not fail and which every
 * run reports. A known bug never belongs in the list.
 */
public final class Differences {
    /**
     * One legitimate difference.
     *
     * @param id the stable id
     * @param check the check
     * @param rule the rule of the check that does not hold
     * @param pattern the case ids it applies to, with {@code *} for any text
     * @param reason why it is not a bug
     * @param approved whether the owner approved it
     * @param ceiling the most the reason explains, or {@code null} for a rule without a measured value
     */
    public record Difference(String id, String check, String rule, String pattern, String reason, boolean approved,
                             Ceiling ceiling) {
        boolean covers(String check, String rule, String caseId) {
            var regex = Pattern.quote(pattern).replace("*", "\\E.*\\Q");
            return this.check.equals(check) && this.rule.equals(rule) && Pattern.matches(regex, caseId);
        }
    }

    /**
     * The largest measured value a difference covers, {@code <factor>*<measure>+<bytes>}: a multiple of another value
     * the case measured, such as the size of the file, and a constant.
     *
     * @param factor the factor
     * @param measure the name of the other value
     * @param constant the constant
     */
    public record Ceiling(double factor, String measure, long constant) {
        private static final Pattern FORM = Pattern.compile("([0-9.]+)\\*([^*+]+)(?:\\+([0-9]+))?");

        static Ceiling parse(String text) {
            var matcher = FORM.matcher(text);
            if (!matcher.matches()) {
                throw new IllegalStateException("a ceiling is <factor>*<measure>+<bytes>: " + text);
            }
            return new Ceiling(Double.parseDouble(matcher.group(1)), matcher.group(2),
                    matcher.group(3) == null ? 0 : Long.parseLong(matcher.group(3)));
        }

        long value(Map<String, Object> measures) {
            if (!(measures.get(measure) instanceof Number number)) {
                throw new IllegalStateException("the case measured no " + measure + " for a ceiling");
            }
            return (long) (factor * number.doubleValue()) + constant;
        }
    }

    private static List<Difference> committed;

    private Differences() {
        throw new AssertionError();
    }

    /** {@return the entries of the committed list} */
    public static synchronized List<Difference> committed() throws IOException {
        if (committed == null) {
            committed = read(repositoryRoot().resolve("tools").resolve("harness").resolve("differences.tsv"));
        }
        return committed;
    }

    /**
     * Reads a list.
     *
     * @param file the file
     * @return the entries
     * @throws IllegalStateException if a row is malformed, has no reason, or repeats an id
     */
    static List<Difference> read(Path file) throws IOException {
        var entries = new ArrayList<Difference>();
        var ids = new HashSet<String>();
        for (var line : Files.readAllLines(file)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            var fields = line.split("\t", -1);
            if (fields.length < 6 || fields.length > 7 || fields[4].isBlank() || !fields[5].matches("yes|no")
                    || !ids.add(fields[0])) {
                throw new IllegalStateException(file + ": expected a new id, a check, a rule, a case, a reason and yes"
                        + " or no: " + line);
            }
            entries.add(new Difference(fields[0], fields[1], fields[2], fields[3], fields[4], fields[5].equals("yes"),
                    fields.length == 7 ? Ceiling.parse(fields[6]) : null));
        }
        return List.copyOf(entries);
    }

    static Optional<Difference> find(List<Difference> entries, String check, String rule, String caseId) {
        return entries.stream().filter(entry -> entry.covers(check, rule, caseId)).findFirst();
    }

    /** {@return the root of the repository, found by walking up from the working directory} */
    public static Path repositoryRoot() {
        for (var directory = Path.of("").toAbsolutePath(); directory != null; directory = directory.getParent()) {
            if (Files.isRegularFile(directory.resolve("tools").resolve("harness").resolve("differences.tsv"))) {
                return directory;
            }
        }
        throw new IllegalStateException("tools/harness not found above " + Path.of("").toAbsolutePath());
    }
}

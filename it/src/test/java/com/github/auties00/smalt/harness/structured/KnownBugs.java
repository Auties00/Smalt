package com.github.auties00.smalt.harness.structured;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The bugs that are known and not fixed yet, {@code tools/fuzz/structured-known.tsv}: the id of a bug, its signature, in
 * which {@code *} stands for any text and {@code {a,b}} for one of these, what its failures say, a regular expression,
 * and what is wrong. Another bug in the same place says something else, and so stays new. A failure of one of them does
 * not end a fuzzing run, so that it does not hide a new one; it is reported in every run and never passes.
 */
final class KnownBugs {
    /**
     * One row.
     *
     * @param id the id of the bug
     * @param signature the signatures it has
     * @param says found in the first line of the message of each of its failures
     * @param note what is wrong
     */
    record Known(String id, String signature, Pattern says, String note) {
        /** Whether a failure is at the place of the bug, whatever it says. */
        boolean isAt(Trial.Failure failure) {
            return Pattern.matches(expression(signature), failure.signature());
        }

        /** A piece of one or several whole messages in which every sign stands for itself. */
        private static final Pattern LITERAL = Pattern.compile("[^\\\\.()\\[\\]*+?{}|^$]++|\\\\[^a-zA-Z0-9]|\\(\\?:|\\||\\)(?=\\$)");

        /** Whether the row spells out the place and every message it knows, so that it can take no other failure. */
        boolean literal() {
            var text = says.pattern();
            if (signature.contains("*") || !text.startsWith("^")) {
                return false;
            }
            // piece by piece: one expression for all of them needs a stack as deep as the row is long
            var piece = LITERAL.matcher(text);
            var at = 1;
            while (piece.region(at, text.length()).lookingAt()) {
                at = piece.end();
            }
            return at > 1 && at == text.length() - 1 && text.charAt(at) == '$';
        }

        boolean covers(Trial.Failure failure) {
            return isAt(failure)
                    && says.matcher(failure.message().lines().findFirst().orElse("")).find();
        }
    }

    private static String expression(String signature) {
        var expression = new StringBuilder();
        var inside = false;
        for (var character : signature.toCharArray()) {
            inside = character == '{' || inside && character != '}';
            expression.append(switch (character) {
                case '*' -> ".*";
                case '{' -> "(?:";
                case '}' -> ")";
                default -> inside && character == ',' ? "|" : Pattern.quote(Character.toString(character));
            });
        }
        return expression.toString();
    }

    private final List<Known> rows;

    private KnownBugs(List<Known> rows) {
        this.rows = rows;
    }

    /** Reads the committed list, or none of it where {@code smalt.structured.known} is {@code none}. */
    static KnownBugs committed() throws IOException {
        return System.getProperty("smalt.structured.known", "").equals("none") ? new KnownBugs(List.of())
                : read(root().resolve("tools").resolve("fuzz").resolve("structured-known.tsv"));
    }

    static KnownBugs read(Path file) throws IOException {
        var rows = new ArrayList<Known>();
        for (var line : Files.readAllLines(file)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            var fields = line.split("\t", -1);
            // a pattern that names neither a step nor a rule would swallow every new bug
            if (fields.length != 4 || fields[0].isBlank() || fields[2].isBlank() || fields[3].isBlank()
                    || !fields[1].matches("[^/*]{3}[^/]*/[^/]*[^/*]{3}.*")) {
                throw new IllegalStateException(file + ": expected an id, a signature that names its step and its rule,"
                        + " what its failures say, and a note: " + line);
            }
            rows.add(new Known(fields[0], fields[1], Pattern.compile(fields[2]), fields[3]));
        }
        return new KnownBugs(List.copyOf(rows));
    }

    List<Known> rows() {
        return rows;
    }

    Optional<Known> find(Trial.Failure failure) {
        return rows.stream().filter(row -> row.covers(failure)).findFirst();
    }

    /** {@return the root of the repository, found by walking up from the working directory} */
    static Path root() {
        for (var directory = Path.of("").toAbsolutePath(); directory != null; directory = directory.getParent()) {
            if (Files.isRegularFile(directory.resolve("tools").resolve("fuzz").resolve("structured-known.tsv"))) {
                return directory;
            }
        }
        throw new IllegalStateException("tools/fuzz not found above " + Path.of("").toAbsolutePath());
    }
}

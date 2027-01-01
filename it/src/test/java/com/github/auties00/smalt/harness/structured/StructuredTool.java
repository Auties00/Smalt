package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.transcode.OutputContainer;
import com.github.auties00.smalt.testkit.harness.Json;
import com.github.auties00.smalt.track.TrackKind;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * The commands {@code tools/fuzz/fuzz.py} runs on structured inputs:
 * <ul>
 *   <li>{@code show <domain> <file>...} prints the descriptions of inputs;</li>
 *   <li>{@code run <file>} runs one description or input and prints every rule that does not hold;</li>
 *   <li>{@code batch <list> <results>} runs a list of descriptions, one a line with bars between its fields, and writes a
 *       line of JSON for each after one with their number, so that what a stopped run left out is missed;</li>
 *   <li>{@code shrink <domain> <directory> <seconds> <file>...} writes the plainest description that fails as each
 *       input does into the directory, a file for each signature;</li>
 *   <li>{@code record <domain> <directory> <file>...} saves the descriptions that fail with known bugs alone, one for
 *       each row of the list, as the texts a build replays;</li>
 *   <li>{@code encode <text> <file>} writes the bytes of a description, for a seed;</li>
 *   <li>{@code random <domain> <count> <seed> <directory>} runs random descriptions without a fuzzer and writes the
 *       plainest description of each signature.</li>
 * </ul>
 */
public final class StructuredTool {
    private StructuredTool() {
        throw new AssertionError();
    }

    /**
     * Runs a command.
     *
     * @param arguments the command and its arguments
     */
    public static void main(String[] arguments) throws Exception {
        var rest = Arrays.asList(arguments).subList(Math.min(1, arguments.length), arguments.length);
        switch (arguments.length == 0 ? "" : arguments[0]) {
            case "show" -> {
                for (var file : rest.subList(1, rest.size())) {
                    System.out.println("# " + file + "\n" + read(rest.getFirst(), Path.of(file)));
                }
            }
            case "run" -> show(Description.parse(Files.readString(Path.of(rest.getFirst()))));
            case "batch" -> batch(Path.of(rest.getFirst()), Path.of(rest.get(1)));
            case "shrink" -> {
                for (var file : rest.subList(3, rest.size())) {
                    try {
                        shrink(read(rest.getFirst(), Path.of(file)), Path.of(rest.get(1)), Long.parseLong(rest.get(2)));
                    } catch (IllegalArgumentException refused) {
                        // the others are shrunken all the same
                        System.out.println("NOT SHRUNKEN\t" + file + "\t" + refused);
                    }
                }
            }
            case "record" -> record(rest.getFirst(), Path.of(rest.get(1)), rest.subList(2, rest.size()));
            case "encode" -> Files.write(Path.of(rest.get(1)), Description.parse(Files.readString(Path.of(
                    rest.getFirst()))).encode());
            case "random" -> random(Domain.named(rest.getFirst()), Integer.parseInt(rest.get(1)), Long.parseLong(
                    rest.get(2)), Path.of(rest.get(3)));
            default -> throw new IllegalArgumentException("show, run, batch, shrink, record, encode or random");
        }
        // the pools of the codecs are daemons, a server of a failed step may not be
        System.exit(0);
    }

    private static Description read(String domain, Path file) throws IOException {
        var data = Files.readAllBytes(file);
        return Description.isText(data) ? Description.parse(new String(data, StandardCharsets.UTF_8))
                : Description.decode(Domain.named(domain), data);
    }

    private static void show(Description description) throws Exception {
        MediaRun.keep = true;
        var trial = Structured.run(description, true);
        System.out.println(description + "# " + trial.steps() + " steps, " + trial.rules() + " rules, judges "
                + trial.judges() + ", skipped " + trial.skips() + ", differences " + trial.differences());
        if (trial.hollow()) {
            System.out.println("# HOLLOW nothing looked at a result, this input did not run");
        }
        System.out.println("# checks of the files " + trial.checks() + ", left out " + trial.leftOut());
        trial.disagreements().forEach((signature, message) -> System.out.println("# DISAGREE " + signature + " "
                + message));
        for (var failure : trial.failures()) {
            System.out.println("# FAILS " + failure.signature() + " " + Structured.known().find(failure)
                    .map(KnownBugs.Known::id).orElse("NEW") + "\n#   " + failure.message().replace("\n", "\n#   "));
        }
    }

    private static void batch(Path list, Path results) throws Exception {
        var texts = Files.readAllLines(list).stream().filter(line -> !line.isBlank() && !line.startsWith("#")).map(line ->
                line.split("\t", 2)[0].strip()).toList();
        Files.writeString(results, Json.write(Map.of("planned", texts, "containers", containers())) + "\n");
        for (var text : texts) {
            var line = new LinkedHashMap<String, Object>();
            line.put("input", text);
            try {
                var description = Description.parse(text.replace('|', '\n'));
                var trial = Structured.run(description, true);
                line.put("steps", trial.steps());
                line.put("rules", trial.rules());
                line.put("looked", trial.looked());
                line.put("checks", trial.checks());
                line.put("leftOut", List.copyOf(trial.leftOut()));
                line.put("operations", trial.operations());
                line.put("facts", trial.facts());
                line.put("compared", List.copyOf(trial.compared()));
                line.put("ran", trial.ran());
                line.put("skips", List.copyOf(trial.skips()));
                line.put("differences", List.copyOf(trial.differences()));
                line.put("excused", trial.excused());
                var failures = new ArrayList<Map<String, Object>>();
                for (var failure : trial.failures()) {
                    failures.add(Map.of("bug", Structured.known().find(failure).map(KnownBugs.Known::id).orElse("NEW"),
                            "signature", failure.signature(), "message", failure.message().lines().findFirst().orElse("")));
                }
                line.put("failures", failures);
            } catch (IllegalArgumentException refused) {
                line.put("refused", String.valueOf(refused.getMessage()));
            }
            Files.writeString(results, Json.write(line) + "\n", StandardOpenOption.APPEND);
        }
    }

    /** What each container of the generator can hold, for the table of all inputs. */
    private static Map<String, Object> containers() {
        var containers = new TreeMap<String, Object>();
        for (var container : MediaDomain.CONTAINERS) {
            containers.put(container.name(), Map.of("audio", names(container, TrackKind.AUDIO), "video", names(container,
                    TrackKind.VIDEO), "timed", MediaDomain.TIMED.contains(container)));
        }
        return containers;
    }

    private static List<String> names(OutputContainer container, TrackKind kind) {
        return MediaDomain.CODECS.stream().filter(codec -> codec.kind() == kind && MediaDomain.holds(container, codec))
                .map(Enum::name).toList();
    }

    private static void shrink(Description description, Path directory, long seconds) throws Exception {
        var trial = Structured.run(description, true);
        if (trial.failures().isEmpty()) {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve("not-reproduced-" + Integer.toHexString(description.hashCode())
                    + ".txt"), description + "# did not fail when it was run again\n");
        }
        var seen = new HashSet<String>();
        for (var failure : trial.failures()) {
            if (seen.add(failure.signature()) && Structured.known().find(failure).isEmpty()) {
                save(Shrinker.shrink(description, same(failure, Structured.known()), seconds), directory);
            }
        }
    }

    /**
     * The failures that are taken for the same while a description shrinks: the same step, rule and format. The traits
     * may go, since shrinking takes away what the failure does not need. A failure that no known bug explains stays one:
     * else it would end as the known bug beside it, and be taken for that.
     */
    static Predicate<Trial.Failure> same(Trial.Failure failure, KnownBugs known) {
        var rule = failure.signature().substring(0, failure.signature().lastIndexOf('/') + 1);
        var unknown = known.find(failure).isEmpty();
        return other -> other.signature().startsWith(rule) && other.signature().indexOf('/', rule.length()) < 0
                && (!unknown || known.find(other).isEmpty());
    }

    private static void save(Shrinker.Shrunken shrunken, Path directory) throws IOException {
        Files.createDirectories(directory);
        var name = shrunken.failure().signature().replaceAll("[^A-Za-z0-9.-]+", "-");
        name = name.substring(0, Math.min(name.length(), 90)) + "-" + Integer.toHexString(shrunken.failure()
                .signature().hashCode()) + ".txt";
        var known = Structured.known().find(shrunken.failure()).map(KnownBugs.Known::id).orElse("NEW");
        Files.writeString(directory.resolve(name), shrunken.description() + "# " + known + " "
                + shrunken.failure().signature() + "\n# " + shrunken.failure().message().replace("\n", "\n# ")
                + "\n# shrunken in " + shrunken.runs() + " runs" + (shrunken.ended() ? "" : ", not to the end") + "\n");
        System.out.println(known + "\t" + shrunken.failure().signature() + "\t" + directory.resolve(name));
    }

    private static void record(String domain, Path directory, List<String> files) throws Exception {
        var left = new ArrayList<>(Structured.known().rows());
        for (var file : files) {
            Description description;
            try {
                description = read(domain, Path.of(file));
            } catch (IllegalArgumentException refused) {
                System.out.println("REFUSED\t" + file + "\t" + refused.getMessage().replace("\n", "\\n"));
                continue;
            }
            var trial = Structured.run(description, true);
            var text = new StringBuilder(description.toString());
            var name = "";
            var unknown = false;
            for (var failure : trial.failures()) {
                var row = Structured.known().find(failure);
                if (row.isEmpty()) {
                    unknown = true;
                    System.out.println("NEW\t" + file + "\t" + failure.signature() + "\t" + failure.message().lines()
                            .findFirst().orElse(""));
                } else if (left.remove(row.get())) {
                    name = name.isEmpty() ? row.get().id() + "-" + failure.signature() : name;
                }
                row.ifPresent(known -> text.append("# ").append(known.id()).append(' ').append(failure.signature())
                        .append("\n# ").append(failure.message().lines().findFirst().orElse("")).append('\n'));
            }
            trial.skips().stream().filter(missing -> missing.startsWith("[input:")).forEach(missing -> text.append(
                    Structured.WITHOUT).append(missing).append('\n'));
            System.out.println((trial.failures().isEmpty() ? "PASSES" : unknown ? "UNSAVED" : name.isEmpty() ? "SAME"
                    : "SAVED") + "\t" + file + (trial.skips().isEmpty() ? "" : "\t" + trial.skips()));
            if (!unknown && !name.isEmpty()) {
                var saved = directory.resolve(description.domain().name());
                Files.createDirectories(saved);
                name = name.replaceAll("[^A-Za-z0-9.-]+", "-");
                Files.writeString(saved.resolve(name.substring(0, Math.min(name.length(), 90)) + ".txt"), text);
            }
        }
        left.forEach(row -> System.out.println("NONE\t" + row.id() + "\t" + row.signature()));
    }

    private static void random(Domain domain, int count, long seed, Path directory) throws Exception {
        var random = new Random(seed);
        var met = new HashSet<String>();
        var started = System.nanoTime();
        for (var index = 0; index < count; index++) {
            var description = Description.random(domain, random);
            var trial = Structured.run(description, index % 4 == 0);
            for (var failure : trial.failures()) {
                if (met.add(failure.signature())) {
                    save(Shrinker.shrink(description, same(failure, Structured.known()), 20), directory);
                }
            }
        }
        System.out.println(count + " descriptions in " + (System.nanoTime() - started) / 1_000_000_000L + " s");
    }
}

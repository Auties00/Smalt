package com.github.auties00.smalt.harness.structured;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.track.Codec;
import com.github.auties00.smalt.track.TrackKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opentest4j.TestAbortedException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Structured inputs: descriptions, signatures, known bugs and shrinking")
class StructuredTest {
    private static final Domain TOY = new Domain("toy", List.of(Field.of("a", "none", "x", "y"),
            Field.upTo("g.count", 200), Field.upTo("g.other", 9), Field.upTo("b", 256)),
            description -> description.plain("a") ? description.without("g.") : description, StructuredTest::toy);

    /** Fails in one way for a count of 40 and more, and in another for an even b above 9. */
    private static void toy(Description description, Trial trial) throws Exception {
        trial.trait(description.number("b") > 100, "large");
        trial.step("first", "x/y", run -> run.expect("count", description.number("g.count") < 40, "count "
                + description.number("g.count")));
        trial.step("second", "x/y", run -> {
            run.expect("stated", true, "");
            if (description.number("b") > 9 && description.number("b") % 2 == 0) {
                throw new IllegalStateException("b is " + description.number("b"));
            }
        });
    }

    @Test
    @DisplayName("any bytes are a description, whose bytes and text give it back")
    void roundTrip() {
        var random = new Random(3);
        for (var domain : Domain.all()) {
            var data = new byte[domain.fields().size() + 3];
            for (var index = 0; index < 3000; index++) {
                random.nextBytes(data);
                var description = Description.decode(domain, data);
                assertEquals(description, Description.decode(domain, description.encode()), domain.name());
                assertEquals(description, Description.parse(description.toString()), domain.name());
            }
            assertEquals(0, Description.decode(domain, new byte[0]).size(), domain.name());
        }
    }

    @Test
    @DisplayName("an input at which nothing looked is a skip with its reason")
    void hollow() throws Exception {
        for (var planted : List.of(new Domain("hollow", TOY.fields(), description -> description, (description, trial) -> {
        }), new Domain("reached", TOY.fields(), description -> description, (description, trial) -> trial.step("end",
                "x/y", run -> run.reached("end"))))) {
            var trial = Structured.run(Description.decode(planted, new byte[0]), true);
            assertTrue(trial.hollow(), planted.name());
            assertTrue(trial.skips().iterator().next().startsWith("[input:not-judged] "), planted.name());
        }
        var trial = Structured.run(Description.decode(TOY, new byte[0]), true);
        assertFalse(trial.hollow());
        assertEquals(java.util.Set.of(), java.util.Set.copyOf(trial.skips()));
    }

    @Test
    @DisplayName("every value of every field is reached by some bytes")
    void everyValue() {
        for (var domain : Domain.all()) {
            var random = new Random(5);
            var seen = new HashSet<String>();
            for (var index = 0; index < 60_000; index++) {
                var description = Description.random(domain, random);
                domain.fields().forEach(field -> seen.add(field.name() + "=" + description.get(field.name())));
            }
            for (var field : domain.fields()) {
                var missing = field.values().stream().filter(value -> !seen.contains(field.name() + "=" + value))
                        // a number of containers or codecs that is rounded down to those there are
                        .filter(value -> !domain.name().equals("writer") || !List.of("container", "codec").contains(
                                field.name())).toList();
                assertEquals(List.of(), missing, domain.name() + " " + field.name());
            }
        }
    }

    @Test
    @DisplayName("a text that says what would not be done is refused")
    void refusedTexts() {
        assertThrows(IllegalArgumentException.class, () -> Description.parse("structured media\ncontainer NONE\n"));
        assertThrows(IllegalArgumentException.class, () -> Description.parse("structured media\nnothing 1\n"));
        assertThrows(IllegalArgumentException.class, () -> Description.parse("structured nothing\n"));
        // an ADTS file holds no Vorbis
        assertThrows(IllegalArgumentException.class, () -> Description.parse("structured media\ncontainer ADTS\n"
                + "t1.codec VORBIS\n"));
    }

    @Test
    @DisplayName("a description shrinks to what one failure needs, whatever else fails")
    void shrinks() throws Exception {
        var description = Description.decode(TOY, new byte[]{2, (byte) 171, 7, (byte) 201});
        var trial = Structured.run(description, false);
        assertEquals(List.of("first/count/x/y/large"), trial.failures().stream().map(Trial.Failure::signature)
                .toList());
        var shrunken = Shrinker.shrink(description, failure -> failure.signature().startsWith("first/count/"), 60);
        assertTrue(shrunken.ended());
        assertEquals("structured toy\na x\ng.count 40\n", shrunken.description().toString());
        assertEquals("first/count/x/y/plain", shrunken.failure().signature());
    }

    @Test
    @DisplayName("a new failure does not shrink to the known bug beside it")
    void shrinksNew(@TempDir Path directory) throws Exception {
        var known = KnownBugs.read(Files.writeString(directory.resolve("known.tsv"),
                "H1\tfirst/count/x/*\t^count 40$\tcounts too far\n"));
        var description = Description.decode(TOY, new byte[]{2, (byte) 171, 7, (byte) 201});
        var failure = Structured.run(description, false).failures().getFirst();
        assertTrue(known.find(failure).isEmpty(), failure.toString());
        var shrunken = Shrinker.shrink(description, StructuredTool.same(failure, known), 60);
        assertTrue(shrunken.ended());
        assertTrue(known.find(shrunken.failure()).isEmpty(), shrunken.failure().toString());
        assertFalse(StructuredTool.same(failure, known).test(new Trial.Failure("first/count/x/y/plain", "count 40")));
    }

    @Test
    @DisplayName("a failure has a signature without numbers, and does not hide the next one")
    void signatures() throws Exception {
        var first = Structured.run(Description.decode(TOY, new byte[]{1, 50, 0, 12}), false).signatures();
        assertEquals(List.of("first/count/x/y/plain", "second/wrong(IllegalStateException b is #)/x/y/plain"), List
                .copyOf(first));
        assertEquals(first, Structured.run(Description.decode(TOY, new byte[]{1, 99, 3, 14}), false).signatures());
    }

    @Test
    @DisplayName("a known bug covers its signatures alone, and names its step and rule")
    void known(@TempDir Path directory) throws Exception {
        var file = Files.writeString(directory.resolve("known.tsv"),
                "# comment\nH1\tfirst/count/x/*\tcount \\d+ of 9$\tcounts too far\n");
        var known = KnownBugs.read(file);
        assertEquals("H1", known.find(new Trial.Failure("first/count/x/y/large", "count 12 of 9\nmore")).orElseThrow()
                .id());
        // the same place, and another rule, another step, or another wrong value
        for (var other : List.of(new Trial.Failure("first/counts/x/y/large", "count 12 of 9"),
                new Trial.Failure("second/count/x/y/plain", "count 12 of 9"),
                new Trial.Failure("first/count/x/y/large", "count -12 of 9"),
                new Trial.Failure("first/count/x/y/large", "something else\ncount 12 of 9"))) {
            assertFalse(known.find(other).isPresent(), other.toString());
        }
        for (var row : List.of("H1\t*\t.\tall", "H1\tfirst/*\t.\tall of a step", "H1\t*/count/x\t.\tany step",
                "H1\tfirst/count/x\t.", "\tfirst/count/x\t.\tno id", "H1\tfirst/count/x\t\tsays nothing")) {
            Files.writeString(file, row + "\n");
            assertThrows(IllegalStateException.class, () -> KnownBugs.read(file), row);
        }
    }

    @Test
    @DisplayName("only the known difference between threads may fail once and not again")
    void comesAndGoes() throws Exception {
        // one that was seen: what the rows know of it is bound to its inputs
        var said = "1 of 1: damaged 9 .........X!!............................. 1 failures with one thread, .........X!!............................. 1 failures with four";
        assertTrue(Structured.comes(new Trial.Failure("damaged/threads/hevc/plain/plain", said)));
        // another difference between threads, and another known bug
        assertFalse(Structured.comes(new Trial.Failure("damaged/threads/hevc/plain/plain", said.replace("1 failures with four", "2 failures with four"))));
        var other = new Trial.Failure("lost/intact/hevc/plain/plain", "1 of 1: lost 1 .!!!-.!!.");
        assertFalse(Structured.comes(other));
    }

    @Test
    @DisplayName("every known bug has a saved description that a build replays")
    void knownAreSaved() throws Exception {
        var gaps = gaps(Path.of("src", "test", "resources", "fuzz-regressions", "StructuredFuzzTest"),
                KnownBugs.committed());
        assertTrue(gaps.isEmpty(), () -> gaps.size() + " gaps:\n" + String.join("\n", gaps));
    }

    @Test
    @DisplayName("another bug at the place of a known one is new: what a planted one said there, for every row")
    void lookalikes() throws Exception {
        var known = KnownBugs.committed();
        // a row that spells out every message it knows takes no other, whatever bug says it
        var missing = new ArrayList<>(known.rows().stream().filter(row -> !row.literal()).toList());
        for (var line : Files.readAllLines(KnownBugs.root().resolve("tools/fuzz/structured-beside.tsv"))) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            var fields = line.split("\t", -1);
            var failure = new Trial.Failure(fields[0], fields[1]);
            assertTrue(known.find(failure).isEmpty(), () -> "taken for a known bug: " + line);
            missing.removeIf(row -> row.isAt(failure));
        }
        assertTrue(missing.isEmpty(), () -> missing.size() + " known bugs without one beside them:\n" + String.join("\n",
                missing.stream().map(row -> row.id() + " " + row.signature()).toList()));
    }

    @Test
    @DisplayName("a row is literal only if every sign of its messages stands for itself")
    void literal() {
        for (var says : List.of("^5 short$", "^5 \\.\\[short\\]$", "^(?:5 short|6 \\(short\\))$", "^" + "5 short".repeat(5000) + "$")) {
            assertTrue(new KnownBugs.Known("H1", "play/length/x", java.util.regex.Pattern.compile(says), "").literal(), says);
        }
        for (var says : List.of("5 short", "^5 short", "^5 short\\$", "^\\d short$", "^5.short$", "^5 (short)?$", "^[56] short$", "^5* short$")) {
            assertFalse(new KnownBugs.Known("H1", "play/length/x", java.util.regex.Pattern.compile(says), "").literal(), says);
        }
        assertFalse(new KnownBugs.Known("H1", "play/*/x", java.util.regex.Pattern.compile("^5 short$"), "").literal());
    }

    @Test
    @DisplayName("every known bug without a saved description and every outdated message is reported, not the first alone")
    void allGaps(@TempDir Path directory) throws Exception {
        var file = directory.resolve("known.tsv");
        Files.writeString(file, "H1\tfirst/count/x\t^now \\d+$\tsaved\nH2\tsecond/count/x\t^now \\d+$\tnever saved\n"
                + "H3\tthird/count/x\t^now \\d+$\tsaved with an older message\n"
                + "H4\tfourth/count/x\t^now \\d+$\tnever saved either\n");
        var saved = Files.createDirectory(directory.resolve("saved"));
        Files.writeString(saved.resolve("good.txt"), "structured toy\n# H1 first/count/x\n# now 1\n");
        var known = KnownBugs.read(file);
        Files.writeString(saved.resolve("old.txt"), "structured toy\n# H3 third/count/x\n# before 3\n");
        var gaps = gaps(saved, known);
        assertEquals(List.of("never saved: H2 second/count/x", "outdated: H3 third/count/x", "never saved: H4 "
                + "fourth/count/x", "outdated: old.txt says H3 third/count/x: before 3"), gaps);
        Files.writeString(saved.resolve("old.txt"), "structured toy\n# H3 third/count/x\n# now 3\n# H2 second/count/x\n"
                + "# now 2\n# H4 fourth/count/x\n# now 4\n");
        assertEquals(List.of(), gaps(saved, known));
    }

    @Test
    @DisplayName("a saved description that gains a known bug, or in which one says something else, fails")
    void saved() {
        var text = "structured toy\n# H1 first/count/x\n# now 1\n";
        var failure = new Trial.Failure("first/count/x", "now 1\nmore");
        Structured.saved(text, List.of(), null);
        // one of several threads says something else each time, in an input in which it was seen before
        var race = new Trial.Failure("short/threads/hevc/x", "any");
        Structured.saved(text + "# H14 short/threads/hevc/x\n# other\n", List.of(failure, race), null);
        Structured.saved(text + "# H14 short/threads/hevc/x\n# other\n", List.of(failure), null);
        assertThrows(AssertionError.class, () -> Structured.saved(text, List.of(failure, race), null));
        // each failure counts as often as it comes, and the first of several too
        var twice = text + "# H1 first/count/x\n# now 5\n# H1 first/count/x\n# now 5\n";
        var five = new Trial.Failure("first/count/x", "now 5");
        Structured.saved(twice, List.of(five, failure, five), null);
        assertThrows(AssertionError.class, () -> Structured.saved(twice, List.of(five, five, five), null));
        assertThrows(AssertionError.class, () -> Structured.saved(twice, List.of(new Trial.Failure("first/count/x", "quite another"), five, five), null));
        assertThrows(AssertionError.class, () -> Structured.saved(text, List.of(failure, failure), null));
        // of a file that another build of a tool made only the numbers may differ
        var made = text + "# made 0123456789ab\n";
        var other = new Trial.Failure("first/count/x", "now 23");
        Structured.saved(made, List.of(failure), "0123456789ab");
        Structured.saved(made, List.of(other), "ba9876543210");
        assertThrows(AssertionError.class, () -> Structured.saved(made, List.of(other), "0123456789ab"));
        assertThrows(AssertionError.class, () -> Structured.saved(made, List.of(new Trial.Failure("first/count/x", "then 1")), "ba9876543210"));
        assertThrows(AssertionError.class, () -> Structured.saved(made, List.of(new Trial.Failure("second/count/x", "now 1")), "ba9876543210"));
        assertThrows(AssertionError.class, () -> Structured.saved(text, List.of(failure, new Trial.Failure("second/count/x", "now 1")), null));
        assertThrows(AssertionError.class, () -> Structured.saved(text, List.of(new Trial.Failure("first/count/x", "now 2")), null));
    }

    @Test
    @DisplayName("less that is looked at in a saved description fails it")
    void looked() {
        var text = "structured toy\n# looked 5 90\n# made 0123456789ab\n";
        Structured.looked(text, 5, 90, null);
        Structured.looked(text, 6, 91, "0123456789ab");
        Structured.looked(text, 5, 88, "ba9876543210");
        Structured.looked("structured toy\n", 0, 0, null);
        assertThrows(AssertionError.class, () -> Structured.looked(text, 4, 90, null));
        assertThrows(AssertionError.class, () -> Structured.looked(text, 5, 89, "0123456789ab"));
        assertThrows(AssertionError.class, () -> Structured.looked(text, 5, 87, "ba9876543210"));
    }

    @Test
    @DisplayName("a judge that falls away from a saved description fails it, also once the bug that kept it away is fixed")
    void judges() {
        var none = "[input:no-judge] nobody reads it";
        var text = "structured toy\n# H1 first/count/x\n# now 1\n";
        Structured.judged(text, Set.of(), Set.of("H1"));
        assertThrows(AssertionError.class, () -> Structured.judged(text, Set.of(none), Set.of("H1")));
        assertThrows(TestAbortedException.class, () -> Structured.judged(text, Set.of("[oracle:ffmpeg] missing"), Set.of()));
        Structured.judged(text + "# without " + none + "\n", Set.of(none), Set.of("H1"));
        assertThrows(AssertionError.class, () -> Structured.judged(text + "# without " + none + "\n", Set.of(none,
                "[input:no-judge] another"), Set.of("H1")));
        assertThrows(AssertionError.class, () -> Structured.judged(text + "# without " + none + "\n", Set.of(), Set.of()));
        var until = text + "# until H1 without " + none + "\n";
        Structured.judged(until, Set.of(none), Set.of("H1"));
        assertThrows(AssertionError.class, () -> Structured.judged(until, Set.of(none), Set.of("H2")));
        assertThrows(AssertionError.class, () -> Structured.judged(until, Set.of(), Set.of("H1")));
    }

    @Test
    @DisplayName("a transcoded sound is heard at its pitch: another rate and another start change nothing, a tone 10 % higher does")
    void pitch() throws Exception {
        var before = tone(8000, 300);
        assertEquals(List.of(), pitch(before, tone(48_000, 300), "plain"));
        assertEquals(1, pitch(before, tone(48_000, 330), "plain").size());
        assertEquals(List.of(), pitch(before, tone(48_000, 330), "pitch"));
        assertEquals(1, pitch(before, tone(48_000, 300), "pitch").size());
    }

    private static List<Trial.Failure> pitch(Heard before, Heard after, String option) throws Exception {
        var trial = new Trial(false, "");
        trial.step("transcode", "matroska/aac/plain", run -> Heard.state(run, before, after, Codec.AAC, option, 0));
        return trial.failures().stream().filter(failure -> failure.signature().contains("/pitch/")).toList();
    }

    /** Returns 3 seconds of a tone, the first third of a second of which is a lower one. */
    private static Heard tone(int rate, int frequency) {
        var samples = new float[3 * rate];
        for (var index = 0; index < samples.length; index++) {
            samples[index] = (float) (0.3 * Math.sin(2 * Math.PI * (index < rate / 3 ? 199 : frequency) * index / rate));
        }
        return new Heard(rate, new float[][]{samples});
    }

    @Test
    @DisplayName("a copy that lost its last pictures is seen by ffmpeg; the check of the copy itself stops before it asks")
    void shorterCopy(@TempDir Path folder) throws Exception {
        for (var pictures : List.of("50", "20")) {
            Oracle.run(Oracle.Tool.FFMPEG, Duration.ofMinutes(1), List.of("-v", "error", "-f", "lavfi", "-i",
                    "testsrc=s=64x64:r=25:d=2", "-frames:v", pictures, "-c:v", "ffv1", folder.resolve(pictures + ".mkv")
                    .toString()));
        }
        var trial = new Trial(true, "");
        for (var pictures : List.of("50", "20")) {
            trial.step("copy", "matroska/ffv1/plain", run -> Outside.alike(run, folder.resolve("50.mkv"), folder.resolve(
                    pictures + ".mkv"), List.of(new Starts.Which(TrackKind.VIDEO, 0))));
        }
        assertEquals(List.of("ffmpeg shows 20 pictures of the copy, 50 of the original"), trial.failures().stream().map(
                Trial.Failure::message).toList());
    }

    /** Returns the known bugs that no saved description holds, and the lines of saved ones that no known bug covers. */
    private static List<String> gaps(Path saved, KnownBugs known) throws Exception {
        var failures = new ArrayList<Trial.Failure>();
        var outdated = new ArrayList<String>();
        try (var files = Files.walk(saved)) {
            for (var file : files.filter(Files::isRegularFile).sorted().toList()) {
                var lines = Files.readAllLines(file);
                for (var index = 0; index + 1 < lines.size(); index++) {
                    // the lines "# <id> <signature>" and "# <message>" that StructuredTool writes
                    var words = lines.get(index).split(" ", 3);
                    if (words.length == 3 && words[0].equals("#") && words[2].contains("/")) {
                        var failure = new Trial.Failure(words[2], lines.get(++index).substring(2));
                        failures.add(failure);
                        if (known.rows().stream().noneMatch(row -> row.id().equals(words[1]) && row.covers(failure))) {
                            outdated.add("outdated: " + file.getFileName() + " says " + words[1] + " " + words[2] + ": "
                                    + failure.message());
                        }
                    }
                }
            }
        }
        var gaps = new ArrayList<String>();
        for (var row : known.rows()) {
            if (failures.stream().noneMatch(row::covers)) {
                // a row of any message, to tell a bug nobody saved from one whose message has changed since
                var any = new KnownBugs.Known(row.id(), row.signature(), java.util.regex.Pattern.compile(""), row.note());
                gaps.add((failures.stream().anyMatch(any::covers) ? "outdated: " : "never saved: ") + row.id() + " "
                        + row.signature());
            }
        }
        gaps.addAll(outdated);
        return gaps;
    }
}

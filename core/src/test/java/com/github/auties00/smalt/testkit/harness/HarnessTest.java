package com.github.auties00.smalt.testkit.harness;

import com.github.auties00.smalt.testkit.Oracle;
import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opentest4j.TestAbortedException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Harness base")
class HarnessTest {
    @Tag("harness")
    @Tag("harness-example")
    private static final class Example {
    }

    @Tag("harness-example")
    private static final class Untagged {
    }

    private static final Check CHECK = Check.of(Example.class);

    @TempDir
    Path directory;

    private Object run(Check.Body<Integer> body, Differences.Difference... differences) throws Exception {
        var report = directory.resolve("report.jsonl");
        Files.deleteIfExists(report);
        var failure = (Throwable) null;
        try {
            CHECK.run("op:mp4/aac/a", new Case<>("mp4/aac", "a", 1), body, List.of(differences), report);
        } catch (Exception | AssertionError thrown) {
            failure = thrown;
        }
        var lines = Files.readAllLines(report);
        assertEquals(1, lines.size());
        var row = Json.parse(lines.getFirst());
        var verdict = Json.at(row, "verdict");
        switch (verdict.toString()) {
            case "pass", "difference" -> assertEquals(null, failure);
            case "skip" -> assertTrue(failure instanceof TestAbortedException, () -> "skipped");
            default -> assertTrue(failure != null && !(failure instanceof TestAbortedException), "the test fails");
        }
        return row;
    }

    @Test
    @DisplayName("a case passes, fails, skips or errs, and says so in the report and to JUnit")
    void verdicts() throws Exception {
        assertEquals("pass", Json.at(run((input, run) -> run.expect("rule", true, "")), "verdict"));
        var failed = run((input, run) -> {
            run.expect("rule", false, "one");
            run.atMost("cost", 5, 4, "a reason");
        });
        assertEquals("fail", Json.at(failed, "verdict"));
        assertEquals(2, Json.list(failed, "details", "broken").size(), "a broken rule does not end the case");
        assertEquals("5", Json.at(failed, "details", "measures", "cost").toString());
        assertEquals("skip", Json.at(run((input, run) -> Skip.now("input:none", "none")), "verdict"));
        assertEquals("fail", Json.at(run((input, run) -> {
            run.expect("rule", false, "one");
            Skip.now("input:none", "none");
        }), "verdict"), "a skip does not hide a broken rule");
        assertEquals("error", Json.at(run((input, run) -> {
            throw new java.io.IOException("broken");
        }), "verdict"));
        assertEquals("error", Json.at(run((input, run) -> run.measure("nothing", 1)), "verdict"),
                "a case that judges nothing is no pass");
    }

    @Test
    @DisplayName("a listed difference covers its rule and case only, and keeps whether it is approved")
    void differences() throws Exception {
        var listed = new Differences.Difference("d1", "example", "rule", "op:mp4/*", "why", false, null);
        var covered = run((input, run) -> run.expect("rule", false, "one"), listed);
        assertEquals("difference", Json.at(covered, "verdict"));
        assertEquals("d1", Json.at(covered, "details", "broken", 0, "difference"));
        assertEquals(false, Json.at(covered, "details", "broken", 0, "approved"));
        assertEquals("fail", Json.at(run((input, run) -> {
            run.expect("rule", false, "one");
            run.expect("other", false, "two");
        }, listed), "verdict"));
        for (var other : List.of(new Differences.Difference("d2", "other", "rule", "*", "why", true, null),
                new Differences.Difference("d3", "example", "rule", "op:mp4", "why", true, null),
                new Differences.Difference("d4", "example", "rule", "op:mp4.aac/a", "why", true, null))) {
            assertEquals("fail", Json.at(run((input, run) -> run.expect("rule", false, "one"), other), "verdict"));
        }
    }

    @Test
    @DisplayName("a difference covers a measured value up to its ceiling")
    void ceilings() throws Exception {
        var listed = new Differences.Difference("d1", "example", "cost", "*", "why", false,
                Differences.Ceiling.parse("1.5*file+10"));
        for (var measured : List.of(160, 161)) {
            var row = run((input, run) -> {
                run.measure("file", 100L);
                run.atMost("cost", measured, 50, "a reason");
            }, listed);
            assertEquals(measured == 160 ? "difference" : "fail", Json.at(row, "verdict"));
        }
        var unbounded = new Differences.Difference("d2", "example", "cost", "*", "why", false, null);
        var row = run((input, run) -> run.atMost("cost", 2, 1, "a reason"), unbounded);
        assertEquals("difference", Json.at(row, "verdict"));
        assertTrue(Json.at(row, "details", "broken", 0) instanceof Map<?, ?> broken && broken.containsKey("ceiling")
                && broken.get("ceiling") == null, "the run can name an entry without a ceiling");
        assertThrows(IllegalStateException.class, () -> Differences.Ceiling.parse("a lot"));
    }

    @Test
    @DisplayName("the committed list of differences is well formed, and a row without a reason is refused")
    void committedDifferences() throws Exception {
        for (var entry : Differences.committed()) {
            assertTrue(!entry.check().equals("cost") || entry.ceiling() != null, entry.id() + " has no ceiling");
        }
        var file = directory.resolve("differences.tsv");
        for (var row : List.of("a\tcost\trule\t*\t\tno", "a\tcost\trule\t*\twhy\tmaybe", "a\tcost\trule\twhy\tno",
                "a\tcost\tr\t*\twhy\tno\na\tcost\ts\t*\twhy\tno")) {
            Files.writeString(file, row);
            assertThrows(IllegalStateException.class, () -> Differences.read(file), row);
        }
    }

    @Test
    @DisplayName("the shards hold every case once, whatever the order of the table")
    void shards() {
        var cases = IntStream.range(0, 23).mapToObj(i -> new Case<>("f", "n" + i, i)).toList();
        for (var parts : new int[]{1, 2, 5, 23, 30}) {
            var seen = new ArrayList<Case<Integer>>();
            for (var part = 1; part <= parts; part++) {
                var shard = CHECK.select("op", cases, part + "/" + parts, "");
                assertTrue(shard.size() <= 23 / parts + 1);
                assertEquals(shard, CHECK.select("op", cases.reversed(), part + "/" + parts, ""));
                seen.addAll(shard);
            }
            assertEquals(23, seen.size());
            assertEquals(23, seen.stream().distinct().count());
        }
        assertEquals(1, CHECK.select("op", cases, "", "/n7$").size());
        assertThrows(IllegalArgumentException.class, () -> CHECK.select("op", cases, "0/2", ""));
        assertThrows(IllegalStateException.class, () -> CHECK.select("op", List.of(cases.get(0), cases.get(0)), "",
                ""));
        assertThrows(IllegalStateException.class, () -> Check.of(Untagged.class));
    }

    @Test
    @DisplayName("JSON is read and written")
    void json() {
        var text = "{\"a\":[1.50,-2e3,true,null],\"b\":{\"c\":\"q\\\"\\\\\\u00e9\\n\"},\"d\":[],\"e\":{}}";
        var value = Json.parse(text);
        assertEquals("q\"\\\u00e9\n", Json.at(value, "b", "c"));
        assertEquals(1.5, ((Json.Num) Json.at(value, "a", 0)).value());
        assertEquals(null, Json.at(value, "a", 9, "x"));
        assertEquals(value, Json.parse(Json.write(value)));
        assertEquals("{\"x\":[1,\"NaN\"]}", Json.write(Map.of("x", List.of(1, Double.NaN))));
        for (var broken : List.of("", "{", "[1", "{\"a\"}", "1 2", "\"a", "tru", "\"\\u12\"", "\"\\")) {
            assertThrows(IllegalArgumentException.class, () -> Json.parse(broken), broken);
        }
    }

    @Test
    @DisplayName("a file of the corpus is made once, and again when its recipe or its input changes")
    void corpus() throws Exception {
        var made = new int[1];
        var base = Recipe.java("test base " + System.nanoTime(), "bin", List.of(), (inputs, output) -> {
            made[0]++;
            Files.write(output, new byte[]{1, 2, 3});
        });
        var file = Corpus.file(base);
        assertEquals(file, Corpus.file(base));
        assertEquals(1, made[0]);
        Recipe.Maker copy = (inputs, output) -> Files.write(output, Files.readAllBytes(inputs.getFirst()));
        var first = Corpus.file(Recipe.java("copy", "bin", List.of(base), copy));
        assertEquals(first, Corpus.file(Recipe.java("copy", "bin", List.of(base), copy)));
        var other = Recipe.java("test other " + System.nanoTime(), "bin", List.of(), (inputs, output) ->
                Files.write(output, new byte[]{4}));
        assertNotEquals(first, Corpus.file(Recipe.java("copy", "bin", List.of(other), copy)));
        assertThrows(IllegalStateException.class, () -> Corpus.file(Recipe.java("empty", "bin", List.of(),
                (inputs, output) -> {
                })));
    }

    @Test
    @DisplayName("a tool that fails or answers nothing is an error, not a pass")
    void judge() throws Exception {
        Oracle.assume(Oracle.Tool.FFPROBE);
        assertEquals("error", Json.at(run((input, run) -> {
            run.expect("rule", true, "");
            run.judge(Oracle.Tool.FFPROBE, "-v", "error", "no-such-file");
        }), "verdict"));
        assertEquals("error", Json.at(run((input, run) -> {
            run.expect("rule", true, "");
            run.judge(Oracle.Tool.FFPROBE, "-v", "error", "-f", "lavfi", "-i", "anullsrc=d=0.1");
        }), "verdict"));
    }

    @Test
    @DisplayName("a program that fails is reported by its seed and cut down to what fails")
    void programs() throws Exception {
        var row = run((input, run) -> Programs.check(run, "fresh", 3, 40, random -> random.nextInt(10), program -> {
            var seven = program.indexOf(7);
            // fails once a 3 comes some time after a 7
            return seven >= 0 && program.subList(seven, program.size()).contains(3) ? "3 after 7" : null;
        }));
        assertEquals("fail", Json.at(row, "verdict"));
        assertEquals(3, Json.list(row, "details", "broken").size());
        for (var broken : Json.list(row, "details", "broken")) {
            var message = Json.at(broken, "message").toString();
            assertTrue(message.matches("seed \\d+: \\[7, 3]: 3 after 7 .*"), message);
        }
        assertEquals("pass", Json.at(run((input, run) -> Programs.check(run, "fresh", 3, 40, random -> random
                .nextInt(10), program -> null)), "verdict"));
    }

    @Test
    @DisplayName("every way gives the bytes of the file, and only the servers that offer ranges are asked for them")
    void ways() throws Exception {
        var data = new byte[300_000];
        new Random(1).nextBytes(data);
        var file = Files.write(directory.resolve("file.bin"), data);
        try (var ways = new Ways(file)) {
            for (var way : Ways.Way.values()) {
                try (var source = ways.open(way)) {
                    var read = new byte[data.length];
                    source.readFully(0, read, 0, read.length);
                    assertTrue(Arrays.equals(data, read), way.id());
                    var unknown = way == Ways.Way.HTTP_NO_LENGTH || way == Ways.Way.STREAM_NO_LENGTH
                            || way == Ways.Way.SHORT_READS_NO_LENGTH;
                    // a source may learn its length at the end of the file, which was just reached
                    assertTrue(source.size() == data.length || unknown && source.size() == -1, way.id());
                }
            }
            assertTrue(Arrays.equals(data, ways.reluctant().readAllBytes()));
        }
    }
}

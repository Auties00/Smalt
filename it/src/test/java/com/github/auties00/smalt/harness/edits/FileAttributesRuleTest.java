package com.github.auties00.smalt.harness.edits;

import com.github.auties00.smalt.testkit.harness.Rules;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tries the rules of a file that may not be written on results that are right and on planted ones. */
@DisplayName("A read-only file: refused in place, replaced with its mode and owner")
class FileAttributesRuleTest {
    private static Map<String, Object> entry(String result, boolean changed, Map<String, ?> before, Map<String, ?> after) {
        return Map.of("result", result, "changed", changed, "files", 1, "before", before, "after", after);
    }

    private static Set<String> broken(Map<String, Object> inPlace, Map<String, Object> rewritten) throws Exception {
        var run = Rules.start("edits", "planted", true);
        FileAttributesTest.judge(Map.of("read-only/in-place", inPlace, "read-only/rewritten", rewritten), run);
        return Rules.broken(run).stream().map(Rules.Broken::rule).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("Linux and macOS")
    void posix() throws Exception {
        var kept = Map.of("mode", "r--r--r--", "owner", "somebody");
        var refused = entry("REFUSED", false, kept, kept);
        var replaced = entry("REWRITTEN", true, kept, kept);
        assertEquals(Set.of(), broken(refused, replaced));
        assertEquals(Set.of("read-only"), broken(entry("IN_PLACE", true, kept, kept), refused));
        assertEquals(Set.of("read-only"), broken(entry("IN_PLACE", true, kept, kept), replaced));
        assertEquals(Set.of("read-only"), broken(refused, refused));
        // refused, and written all the same
        assertEquals(Set.of("result"), broken(entry("REFUSED", true, kept, kept), replaced));
        assertEquals(Set.of("attribute.mode"), broken(refused, entry("REWRITTEN", true, kept,
                Map.of("mode", "rw-r--r--", "owner", "somebody"))));
        assertEquals(Set.of("attribute.owner"), broken(refused, entry("REWRITTEN", true, kept,
                Map.of("mode", "r--r--r--", "owner", "root"))));
    }

    @Test
    @DisplayName("Windows: both or none")
    void windows() throws Exception {
        var kept = Map.of("read-only", true, "hidden", false);
        var refused = entry("REFUSED", false, kept, kept);
        var replaced = entry("REWRITTEN", true, kept, kept);
        assertEquals(Set.of(), broken(refused, refused));
        assertEquals(Set.of(), broken(entry("IN_PLACE", true, kept, kept), replaced));
        assertEquals(Set.of("read-only"), broken(refused, replaced));
    }
}

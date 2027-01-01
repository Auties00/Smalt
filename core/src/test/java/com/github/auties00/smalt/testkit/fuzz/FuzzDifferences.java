package com.github.auties00.smalt.testkit.fuzz;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * What the fuzz targets accept although it looks like a finding: unchecked exceptions that Smalt documents, and
 * differences between two ways of reading a file. The test resource {@code fuzz-differences.tsv} lists them with a
 * reason and the owner's approval; everything else is a finding.
 */
final class FuzzDifferences {
    /** The resource, whose rows are an identifier, {@code yes} or {@code no} for the approval, and the reason. */
    private static final String RESOURCE = "/fuzz-differences.tsv";

    private static final Set<String> LISTED = read();

    private FuzzDifferences() {
        throw new AssertionError();
    }

    /**
     * Fails unless an identifier is listed.
     *
     * @param id the identifier
     */
    static void require(String id) {
        if (!LISTED.contains(id)) {
            throw new AssertionError(id + " is not in " + RESOURCE);
        }
    }

    private static Set<String> read() {
        var listed = new HashSet<String>();
        try (InputStream resource = FuzzDifferences.class.getResourceAsStream(RESOURCE)) {
            for (var line : new String(resource.readAllBytes(), StandardCharsets.UTF_8).split("\r?\n")) {
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                var columns = line.split("\t");
                if (columns.length != 3 || !Set.of("yes", "no").contains(columns[1]) || columns[2].isBlank()) {
                    throw new AssertionError("a row needs an identifier, yes or no, and a reason: " + line);
                }
                listed.add(columns[0]);
            }
        } catch (IOException exception) {
            throw new AssertionError(exception);
        }
        return Set.copyOf(listed);
    }
}

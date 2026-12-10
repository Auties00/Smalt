package com.github.auties00.smalt.internal.subtitle;

import com.github.auties00.smalt.MediaLimits;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares the TTML2 and IMSC 1.1 styles Smalt carries, and the images of the image profile, with what imscJS, the
 * IMSC reference implementation, computes for the documents of the W3C IMSC test suite that use them:
 * {@code src/test/resources/subtitle/imsc-styles.tsv}, written by {@code tools/testdata/imsc-oracle/styles.js},
 * records for every stretch between two media time events the region geometry, text alignment and runs of each
 * paragraph shown (their text color with the region opacity applied, outline and first shadow) and the area,
 * source and forced display of each image shown. Each paragraph must be shown by a cue with the same text whose
 * characters carry the same effects (lengths within a hundredth of a reference pixel) and whose placement is the
 * anchor of that region and alignment; each image must be one of the document's images.
 */
@DisplayName("W3C IMSC test suite, styles and images")
class ImscStylesConformanceTest {
    private static final String VECTOR = "imsc-tests-b7f88fe.zip";

    private static final String PREFIX = "imsc-tests-b7f88fee6a181126931a254408440f38d8985224/";

    private static final Path REFERENCE = Path.of("src", "test", "resources", "subtitle", "imsc-styles.tsv");

    /** The geometric tolerance, in fractions of the root container. */
    private static final double GEOMETRY = 1e-3;

    /** The length tolerance, in reference pixels. */
    private static final double LENGTH = 0.01;

    @TestFactory
    @DisplayName("every paragraph and image has the effects, placement and area imscJS computes")
    Stream<DynamicTest> documents() throws IOException {
        var expected = new LinkedHashMap<String, List<String[]>>();
        for (var line : Files.readAllLines(REFERENCE, StandardCharsets.UTF_8)) {
            if (!line.startsWith("#") && !line.isBlank()) {
                var fields = line.split("\t", -1);
                expected.computeIfAbsent(fields[1], ignored -> new ArrayList<>()).add(fields);
            }
        }
        var documents = new LinkedHashMap<String, byte[]>();
        try (var zip = new ZipInputStream(Conformance.open(Conformance.vector(VECTOR)))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                var name = entry.getName().startsWith(PREFIX) ? entry.getName().substring(PREFIX.length()) : "";
                if (expected.containsKey(name)) {
                    documents.put(name, zip.readAllBytes());
                }
            }
        }
        assertEquals(expected.keySet(), documents.keySet(), "every reference document is in the suite");
        assertTrue(expected.size() >= 40, "the reference covers the documents that use the styles");
        var tests = new ArrayList<DynamicTest>();
        for (var entry : expected.entrySet()) {
            var data = documents.get(entry.getKey());
            tests.add(DynamicTest.dynamicTest(entry.getKey(), () -> check(entry.getKey(), TtmlDocument.parse(data, MediaLimits.DEFAULT),
                    entry.getValue())));
        }
        return tests.stream();
    }

    private static void check(String name, TtmlDocument document, List<String[]> lines) {
        for (var fields : lines) {
            var start = Long.parseLong(fields[2]);
            var end = Long.parseLong(fields[3]);
            var middle = start + (end - start) / 2;
            var x = Double.parseDouble(fields[4]);
            var y = Double.parseDouble(fields[5]);
            var width = Double.parseDouble(fields[6]);
            var height = Double.parseDouble(fields[7]);
            var where = name + " from " + start + " to " + end + " us";
            if (fields[0].equals("I")) {
                var found = false;
                for (var image : document.images()) {
                    found |= image.startMicros() <= middle && middle < image.endMicros()
                            && Math.abs(image.x() - x) < GEOMETRY && Math.abs(image.y() - y) < GEOMETRY
                            && Math.abs(image.width() - width) < GEOMETRY && Math.abs(image.height() - height) < GEOMETRY
                            && fields[8].equals(image.reference()) && image.forced() == Boolean.parseBoolean(fields[9]);
                }
                assertTrue(found, where + ": the image " + String.join(" ", fields) + " in " + images(document));
                continue;
            }
            var expectedEffects = new ArrayList<String>();
            var text = new StringBuilder();
            for (var index = 10; index < fields.length; index++) {
                if (fields[index].equals("\\n")) {
                    text.append('\n');
                    continue;
                }
                var parts = fields[index].split("\u001f", -1);
                text.append(parts[0].replace("\\n", "\n"));
                effects(parts[0].replace("\\n", ""), parts[1] + "|" + parts[2] + "|" + parts[3], expectedEffects);
            }
            var plain = normalize(text.toString());
            if (plain.isEmpty()) {
                continue;
            }
            var column = switch (fields[8]) {
                case "center" -> 1;
                case "end", "right" -> 2;
                default -> 0;
            };
            var row = switch (fields[9]) {
                case "center" -> 1;
                case "after" -> 0;
                default -> 2;
            };
            AssertionError mismatch = null;
            var matched = false;
            for (var cue : document.cues()) {
                if (matched || cue.startMicros() > middle || middle >= cue.endMicros()
                        || !normalize(cue.text().plain()).equals(plain)) {
                    continue;
                }
                try {
                    checkCue(cue.text(), expectedEffects, x + width * column / 2.0, y + height * (2 - row) / 2.0,
                            row * 3 + column + 1, where);
                    matched = true;
                } catch (AssertionError error) {
                    mismatch = mismatch == null ? error : mismatch;
                }
            }
            if (!matched) {
                throw mismatch != null ? mismatch : new AssertionError(where + ": no cue shows " + plain);
            }
        }
    }

    /** Checks the effects and placement of a cue that shows a paragraph. */
    private static void checkCue(StyledText styled, List<String> expectedEffects, double anchorX, double anchorY,
                                 int alignment, String where) {
        var actualEffects = new ArrayList<String>();
        for (var run : styled.runs()) {
            effects(run.text(), describe(run), actualEffects);
        }
        assertEffects(expectedEffects, actualEffects, where);
        if (styled.hasPosition()) {
            assertEquals(anchorX, styled.x(), GEOMETRY, where + ": the horizontal anchor");
            assertEquals(anchorY, styled.y(), GEOMETRY, where + ": the vertical anchor");
        } else {
            var column = (alignment - 1) % 3;
            var row = (alignment - 1) / 3;
            // Smalt keeps the default placement of an alignment for an anchor within 0.05 of it; the reference
            // geometry is rounded to GEOMETRY
            var near = 0.05 + GEOMETRY;
            assertEquals(column / 2.0 * 0.94 + 0.03, anchorX, near, where + ": an anchor near the default one");
            assertEquals((2 - row) / 2.0 * 0.94 + 0.03, anchorY, near, where + ": an anchor near the default one");
        }
        assertEquals(alignment, styled.alignment() == 0 ? 2 : styled.alignment(), where + ": the alignment");
    }

    /** Appends the effects of each visible character, as {@code char=effects}. */
    private static void effects(String text, String effects, List<String> out) {
        text.codePoints().filter(codePoint -> !Character.isWhitespace(codePoint))
                .forEach(codePoint -> out.add(Character.toString(codePoint) + "=" + effects));
    }

    /** Describes a run's effects as the reference does: color, outline and shadow. */
    private static String describe(StyledText.Run run) {
        var color = run.color() == StyledText.NO_COLOR ? 0xFFFFFFFFL : run.color();
        var outline = run.outline().present() ? hex(run.outline().color()) + ":" + run.outline().thickness() : "none";
        var shadow = run.shadow().present() ? hex(run.shadow().color()) + ":" + run.shadow().x() + ":"
                + run.shadow().y() + ":" + run.shadow().blur() : "none";
        return hex(color) + "|" + outline + "|" + shadow;
    }

    private static String hex(long argb) {
        return String.format(Locale.ROOT, "%06x%02x", argb & 0xFFFFFF, argb >>> 24 & 0xFF);
    }

    /** Compares two per-character effect lists, lengths within the tolerance. */
    private static void assertEffects(List<String> expected, List<String> actual, String where) {
        assertEquals(expected.size(), actual.size(), where + ": the visible characters");
        for (var index = 0; index < expected.size(); index++) {
            var a = expected.get(index).split("[=|:]", -1);
            var b = actual.get(index).split("[=|:]", -1);
            assertEquals(a.length, b.length, where + ": " + expected.get(index) + " shown as " + actual.get(index));
            for (var part = 0; part < a.length; part++) {
                if (a[part].matches("-?[0-9.]+(E-?[0-9]+)?") && b[part].matches("-?[0-9.]+(E-?[0-9]+)?")
                        && part > 0 && !a[part].matches("[0-9a-f]{8}")) {
                    assertEquals(Double.parseDouble(a[part]), Double.parseDouble(b[part]), LENGTH,
                            where + ": " + expected.get(index) + " shown as " + actual.get(index));
                } else {
                    assertEquals(a[part], b[part], where + ": " + expected.get(index) + " shown as " + actual.get(index));
                }
            }
        }
    }

    private static String normalize(String text) {
        return text.replaceAll("\\s+", " ").strip();
    }

    private static Map<String, String> images(TtmlDocument document) {
        var result = new LinkedHashMap<String, String>();
        for (var image : document.images()) {
            result.put(image.reference(), image.startMicros() + "-" + image.endMicros() + " " + image.x() + ","
                    + image.y() + " " + image.width() + "x" + image.height() + " forced=" + image.forced());
        }
        return result;
    }
}

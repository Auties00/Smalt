package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.subtitle.WebVttDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.internal.subtitle.WebVttRegion;
import com.github.auties00.smalt.internal.subtitle.WebVttText;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parses the WebVTT files of the web-platform-tests ({@code webvtt/parsing}): the file parsing tests, whose
 * expectations are JavaScript assertions on the cues a browser builds (the count of cues, and the identifier, text,
 * start and end time of a cue, which are checked here; assertions on other cue attributes and on style sheets, which
 * Smalt's cues do not carry, are counted and left), the region tests, whose assertions on the region of each cue are
 * checked against the regions of the header and the cue settings, the cue text parsing tests, whose expectations are
 * the DOM trees of the cue text (the text of the tree's text nodes, in order, is checked against the plain text of the
 * cue), and the signature tests, every file of which a parser must reject.
 */
@DisplayName("WebVTT parsing (web-platform-tests)")
class WebVttConformanceTest {
    private static String read(String name) throws IOException {
        return Files.readString(Conformance.vector(name), StandardCharsets.UTF_8);
    }

    private static List<SubtitleCue> parse(String text) throws IOException, MediaException, InterruptedException {
        return Subtitles.read(MediaSource.of(text.getBytes(StandardCharsets.UTF_8)),
                SubtitleReaderOptions.builder().sourceMarkup().build());
    }

    static List<String> files() throws IOException {
        return Conformance.vectors("wpt-webvtt-").stream().filter(name -> name.endsWith(".test")).toList();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("files")
    @DisplayName("builds the cues the test's assertions describe")
    void file(String name) throws IOException, MediaException, InterruptedException {
        var test = read(name);
        var separator = test.indexOf("\n===\n");
        assertTrue(separator > 0, name);
        var script = test.substring(0, separator);
        // the file part writes the characters a text editor would not keep as escapes, which the suite's build
        // script resolves
        var vtt = resolveCodes(test.substring(separator + 5));
        List<SubtitleCue> cues;
        try {
            cues = parse(vtt);
        } catch (MediaException.Malformed rejected) {
            cues = List.of();
        }
        var checked = 0;
        var length = Pattern.compile("assert_equals\\(cues\\.length, (\\d+)\\)").matcher(script);
        if (length.find()) {
            assertEquals(Integer.parseInt(length.group(1)), cues.size(), name + " cue count");
            checked++;
        }
        var property = Pattern.compile("assert_equals\\(cues\\[(\\d+)\\]\\.(id|text|startTime|endTime), "
                + "(\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*'|[0-9.]+)\\)").matcher(script);
        while (property.find()) {
            var cue = cues.get(Integer.parseInt(property.group(1)));
            var value = property.group(3);
            switch (property.group(2)) {
                case "id" -> assertEquals(unquote(value), cue.identifier() == null ? "" : cue.identifier(),
                        name + " id of cue " + property.group(1));
                case "text" -> assertEquals(unquote(value), cue.text(), name + " text of cue " + property.group(1));
                case "startTime" -> assertEquals(Double.parseDouble(value), cue.startMicros() / 1e6, 1e-9,
                        name + " start of cue " + property.group(1));
                default -> assertEquals(Double.parseDouble(value), cue.endMicros() / 1e6, 1e-9,
                        name + " end of cue " + property.group(1));
            }
            checked++;
        }
        assertTrue(checked > 0 || !script.contains("cues"), name + ": no assertion checked");
    }

    /**
     * Resolves the escapes of the file part of a test as the suite's build script does ({@code tools/build.py}
     * decodes it with Python's {@code unicode_escape} codec): the single-character escapes, a backslash
     * and {@code x} with two hexadecimal digits or {@code u} with four, octal escapes, and a backslash before a line feed, which joins the lines.
     */
    private static String resolveCodes(String text) {
        var out = new StringBuilder(text.length());
        for (var index = 0; index < text.length(); index++) {
            var c = text.charAt(index);
            if (c != '\\' || index + 1 >= text.length()) {
                out.append(c);
                continue;
            }
            var next = text.charAt(++index);
            switch (next) {
                case '\n' -> { }
                case '\\', '\'', '"' -> out.append(next);
                case 'a' -> out.append('\u0007');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 't' -> out.append('\t');
                case 'v' -> out.append('\u000B');
                case 'x' -> {
                    out.append((char) Integer.parseInt(text.substring(index + 1, index + 3), 16));
                    index += 2;
                }
                case 'u' -> {
                    out.append((char) Integer.parseInt(text.substring(index + 1, index + 5), 16));
                    index += 4;
                }
                default -> {
                    if (next >= '0' && next <= '7') {
                        var end = index + 1;
                        while (end < text.length() && end < index + 3 && text.charAt(end) >= '0'
                                && text.charAt(end) <= '7') {
                            end++;
                        }
                        out.append((char) Integer.parseInt(text.substring(index, end), 8));
                        index = end - 1;
                    } else {
                        out.append('\\').append(next);
                    }
                }
            }
        }
        return out.toString();
    }

    /** Resolves the escapes of a JavaScript string literal. */
    private static String unquote(String literal) {
        return unescape(literal.substring(1, literal.length() - 1));
    }

    /** Resolves the backslash escapes of the tests: n, t, r, f, a backslash, quotes, x and two and u and four hex digits. */
    private static String unescape(String text) {
        var out = new StringBuilder();
        for (var index = 0; index < text.length(); index++) {
            var c = text.charAt(index);
            if (c != '\\' || index + 1 >= text.length()) {
                out.append(c);
                continue;
            }
            var next = text.charAt(++index);
            switch (next) {
                case 'n' -> out.append('\n');
                case 't' -> out.append('\t');
                case 'r' -> out.append('\r');
                case 'f' -> out.append('\f');
                case 'x' -> {
                    out.append((char) Integer.parseInt(text.substring(index + 1, index + 3), 16));
                    index += 2;
                }
                case 'u' -> {
                    out.append((char) Integer.parseInt(text.substring(index + 1, index + 5), 16));
                    index += 4;
                }
                default -> out.append(next);
            }
        }
        return out.toString();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"wpt-webvtt-cue-text-entities.dat", "wpt-webvtt-cue-text-tags.dat",
            "wpt-webvtt-cue-text-text.dat", "wpt-webvtt-cue-text-timestamps.dat",
            "wpt-webvtt-cue-text-tree-building.dat"})
    @DisplayName("parses cue text to the text nodes of the expected tree")
    void cueText(String name) throws IOException, MediaException, InterruptedException {
        var tests = read(name).split("(?m)^#data\\n");
        var count = 0;
        for (var test : tests) {
            if (test.isBlank()) {
                continue;
            }
            var data = unescape(test.substring(0, test.indexOf("\n#errors")));
            var tree = test.substring(test.indexOf("#document-fragment") + "#document-fragment".length());
            var expected = new StringBuilder();
            var node = Pattern.compile("(?m)^\\|\\s*\"(.*)\"$").matcher(tree);
            while (node.find()) {
                expected.append(unescape(node.group(1)));
            }
            var cues = parse("WEBVTT\n\n00:00.000 --> 00:01.000\n" + data + "\n");
            var actual = new StringBuilder();
            for (var cue : cues) {
                actual.append(Subtitles.plainText(cue.text(), SubtitleMarkup.WEBVTT));
            }
            assertEquals(expected.toString(), actual.toString(), name + ": " + data);
            count++;
        }
        assertTrue(count >= 5, count + " cases");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"wpt-webvtt-empty.vtt", "wpt-webvtt-signature-formfeed.vtt",
            "wpt-webvtt-signature-invalid-whitespace.vtt", "wpt-webvtt-signature-invalid.vtt",
            "wpt-webvtt-signature-lowercase.vtt", "wpt-webvtt-signature-missing-whitespace.vtt",
            "wpt-webvtt-signature-missing.vtt", "wpt-webvtt-signature-null.vtt", "wpt-webvtt-signature-partial.vtt",
            "wpt-webvtt-signature-two-boms.vtt", "wpt-webvtt-signature-websrt.vtt"})
    @DisplayName("rejects every file of the invalid signature test (signature-invalid.html)")
    void invalidSignature(String name) throws IOException {
        assertTrue(read("wpt-webvtt-signature-invalid.html").contains(name.substring("wpt-webvtt-".length())));
        byte[] bytes;
        bytes = Files.readAllBytes(Conformance.vector(name));
        // the test loads each file as a text track, which is parsed as WebVTT whatever it holds
        assertThrows(MediaException.class, () -> new WebVttDemuxer(MediaSource.of(bytes)), name);
    }

    @Test
    @DisplayName("reads the cues of the region tests (header-regions.html, regions-edge-case.html)")
    void regions() throws IOException, MediaException, InterruptedException {
        for (var test : List.of(new String[]{"wpt-webvtt-header-regions", "10"},
                new String[]{"wpt-webvtt-regions-edge-case", "4"})) {
            var html = read(test[0] + ".html");
            assertTrue(html.contains("cues.length, " + test[1] + ")"), test[0]);
            assertEquals(Integer.parseInt(test[1]), parse(read(test[0] + ".vtt")).size(), test[0]);
        }
    }

    /** Returns the region of each cue of a file, in cue order. */
    private static List<WebVttRegion> cueRegions(String vtt) throws MediaException.Malformed {
        var document = WebVttText.parse(vtt);
        var regions = new ArrayList<WebVttRegion>();
        for (var cue : document.cues()) {
            regions.add(WebVttRegion.of(document.layout().regions(), cue.settings()));
        }
        return regions;
    }

    /** Returns the script and the resolved file of a parsing test. */
    private static String[] test(String name) throws IOException {
        var test = read(name);
        var separator = test.indexOf("\n===\n");
        return new String[]{test.substring(0, separator), resolveCodes(test.substring(separator + 5))};
    }

    /** Returns the elements of the array literal a script assigns to a variable, split at the top-level commas. */
    private static List<String> array(String script, String variable) {
        var start = script.indexOf(variable + " = [") + variable.length() + 3;
        var depth = 0;
        var elements = new ArrayList<String>();
        var current = new StringBuilder();
        for (var index = start; ; index++) {
            var c = script.charAt(index);
            if (c == '[' && depth++ == 0) {
                continue;
            }
            if (c == ']' && --depth == 0) {
                if (!current.toString().isBlank()) {
                    elements.add(current.toString().strip());
                }
                return elements;
            }
            if (c == ',' && depth == 1) {
                elements.add(current.toString().strip());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
    }

    /** Returns the count and the expected value of the loop a script checks its invalid regions with. */
    private static String[] invalidLoop(String script, String property) {
        var loop = Pattern.compile("for \\(var i = 0; i < (\\d+); i\\+\\+\\)").matcher(script);
        assertTrue(loop.find(), "no loop over the invalid regions");
        var value = Pattern.compile("assert_equals\\(regions\\[index\\]\\." + property + ", ([^,]+),")
                .matcher(script.substring(loop.end()));
        assertTrue(value.find(), "no assertion in the loop over the invalid regions");
        return new String[]{loop.group(1), value.group(1)};
    }

    @Test
    @DisplayName("parses the regions of header-regions.html, whose cues give the expected region as JSON")
    void headerRegions() throws IOException, MediaException.Malformed {
        var html = read("wpt-webvtt-header-regions.html");
        var defaults = new HashMap<String, String>();
        var entry = Pattern.compile("\\n\\s*(\\w+): ([0-9.]+|'')").matcher(html.substring(html.indexOf("regionDefaults"),
                html.indexOf("};")));
        while (entry.find()) {
            defaults.put(entry.group(1), entry.group(2).equals("''") ? "" : entry.group(2));
        }
        assertEquals(7, defaults.size(), defaults.toString());
        var document = WebVttText.parse(read("wpt-webvtt-header-regions.vtt"));
        assertEquals(10, document.cues().size());
        for (var cue : document.cues()) {
            var region = WebVttRegion.of(document.layout().regions(), cue.settings());
            if (cue.text().equals("\"no region\"")) {
                assertNull(region, cue.settings());
                continue;
            }
            assertNotNull(region, cue.settings());
            var expected = new HashMap<>(defaults);
            var field = Pattern.compile("\"(\\w+)\":\"?([^,\"}]*)\"?").matcher(cue.text());
            while (field.find()) {
                expected.put(field.group(1), field.group(2));
            }
            assertEquals(Double.parseDouble(expected.get("width")), region.width(), cue.settings());
            assertEquals(Long.parseLong(expected.get("lines")), region.lines(), cue.settings());
            assertEquals(Double.parseDouble(expected.get("regionAnchorX")), region.regionAnchorX(), cue.settings());
            assertEquals(Double.parseDouble(expected.get("regionAnchorY")), region.regionAnchorY(), cue.settings());
            assertEquals(Double.parseDouble(expected.get("viewportAnchorX")), region.viewportAnchorX(), cue.settings());
            assertEquals(Double.parseDouble(expected.get("viewportAnchorY")), region.viewportAnchorY(), cue.settings());
            assertEquals(expected.get("scroll").equals("up"), region.scrollUp(), cue.settings());
        }
    }

    @Test
    @DisplayName("parses the regions of regions-edge-case.html")
    void regionsEdgeCase() throws IOException, MediaException.Malformed {
        var html = read("wpt-webvtt-regions-edge-case.html");
        var regions = cueRegions(read("wpt-webvtt-regions-edge-case.vtt"));
        var checked = 0;
        var lines = Pattern.compile("assert_equals\\(region(\\d)\\.lines, (\\d+)\\)").matcher(html);
        while (lines.find()) {
            assertEquals(Long.parseLong(lines.group(2)), regions.get(Integer.parseInt(lines.group(1)) - 1).lines(),
                    "region " + lines.group(1));
            checked++;
        }
        var ids = Pattern.compile("assert_equals\\(region(\\d)\\.id, \"(\\w+)\"\\)").matcher(html);
        while (ids.find()) {
            assertEquals(ids.group(2), regions.get(Integer.parseInt(ids.group(1)) - 1).id(), "region " + ids.group(1));
            checked++;
        }
        assertEquals(8, checked);
    }

    @Test
    @DisplayName("parses the region identifiers, lines and scroll of regions-id, regions-lines and regions-scroll")
    void regionSettings() throws IOException, MediaException.Malformed {
        var id = test("wpt-webvtt-regions-id.test");
        var idRegions = cueRegions(id[1]);
        var lines = Pattern.compile("assert_equals\\(region(\\d)\\.lines, (\\d+)\\)").matcher(id[0]);
        var count = 0;
        while (lines.find()) {
            assertEquals(Long.parseLong(lines.group(2)), idRegions.get(Integer.parseInt(lines.group(1)) - 1).lines(),
                    "regions-id region " + lines.group(1));
            count++;
        }
        assertEquals(4, count);

        var linesTest = test("wpt-webvtt-regions-lines.test");
        var lineRegions = cueRegions(linesTest[1]);
        var valid = array(linesTest[0], "valid_lines");
        for (var index = 0; index < valid.size(); index++) {
            assertEquals(Long.parseLong(valid.get(index)), lineRegions.get(index).lines(), "regions-lines " + index);
        }
        var invalid = invalidLoop(linesTest[0], "lines");
        for (var index = 0; index < Integer.parseInt(invalid[0]); index++) {
            assertEquals(Long.parseLong(invalid[1]), lineRegions.get(valid.size() + index).lines(),
                    "regions-lines " + (valid.size() + index));
        }
        assertEquals(valid.size() + Integer.parseInt(invalid[0]), lineRegions.size());

        var scroll = test("wpt-webvtt-regions-scroll.test");
        var scrollRegions = cueRegions(scroll[1]);
        var expected = array(scroll[0], "valid_lines");
        assertEquals(expected.size(), scrollRegions.size());
        for (var index = 0; index < expected.size(); index++) {
            assertEquals(expected.get(index).equals("'up'"), scrollRegions.get(index).scrollUp(),
                    "regions-scroll " + index);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"regionanchor", "viewportanchor"})
    @DisplayName("parses the anchors of regions-regionanchor and regions-viewportanchor")
    void regionAnchors(String setting) throws IOException, MediaException.Malformed {
        var region = setting.equals("regionanchor");
        var property = region ? "regionAnchor" : "viewportAnchor";
        var test = test("wpt-webvtt-regions-" + setting + ".test");
        var regions = cueRegions(test[1]);
        var valid = array(test[0], "valid_anchors");
        var invalidX = invalidLoop(test[0], property + "X");
        var invalidY = invalidLoop(test[0], property + "Y");
        assertEquals(valid.size() + Integer.parseInt(invalidX[0]), regions.size());
        for (var index = 0; index < regions.size(); index++) {
            String[] pair = index < valid.size() ? valid.get(index).replaceAll("[\\[\\]\\s]", "").split(",")
                    : new String[]{invalidX[1], invalidY[1]};
            var cueRegion = regions.get(index);
            assertEquals(Double.parseDouble(pair[0]), region ? cueRegion.regionAnchorX() : cueRegion.viewportAnchorX(),
                    setting + " " + index);
            assertEquals(Double.parseDouble(pair[1]), region ? cueRegion.regionAnchorY() : cueRegion.viewportAnchorY(),
                    setting + " " + index);
        }
    }

    @Test
    @DisplayName("assigns the regions of settings-region and regions-old to their cues")
    void cueRegionSettings() throws IOException, MediaException.Malformed {
        var test = test("wpt-webvtt-settings-region.test");
        var regions = cueRegions(test[1]);
        // valid_regions names the regions of the first two cues (and null); the loop after it expects no region
        var expected = array(test[0], "valid_regions");
        assertEquals(List.of("fooRegion", "barRegion", "barRegion", "null", "fooRegion"), expected);
        var foo = regions.get(0);
        var bar = regions.get(1);
        assertNotNull(foo);
        assertNotNull(bar);
        assertTrue(!foo.equals(bar));
        for (var index = 0; index < expected.size(); index++) {
            var wanted = switch (expected.get(index)) {
                case "fooRegion" -> foo;
                case "barRegion" -> bar;
                default -> null;
            };
            assertEquals(wanted, regions.get(index), "settings-region cue " + index);
        }
        var loop = Pattern.compile("for \\(var i = 0; i < (\\d+); i\\+\\+\\)").matcher(test[0]);
        assertTrue(loop.find());
        assertEquals(expected.size() + Integer.parseInt(loop.group(1)), regions.size());
        for (var index = expected.size(); index < regions.size(); index++) {
            assertNull(regions.get(index), "settings-region cue " + index);
        }

        var old = test("wpt-webvtt-regions-old.test");
        var oldRegions = cueRegions(old[1]);
        var nulls = Pattern.compile("assert_equals\\(cues\\[(\\d)\\]\\.region, null\\)").matcher(old[0]);
        var count = 0;
        while (nulls.find()) {
            assertNull(oldRegions.get(Integer.parseInt(nulls.group(1))));
            count++;
        }
        assertEquals(2, count);
    }

}

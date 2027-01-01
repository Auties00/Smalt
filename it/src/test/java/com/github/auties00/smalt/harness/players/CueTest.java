package com.github.auties00.smalt.harness.players;

import com.github.auties00.smalt.subtitle.SubtitleCue;
import com.github.auties00.smalt.subtitle.SubtitleFont;
import com.github.auties00.smalt.subtitle.SubtitleMarkup;
import com.github.auties00.smalt.subtitle.SubtitleRenderer;
import com.github.auties00.smalt.subtitle.SubtitleStyle;
import com.github.auties00.smalt.testkit.Conformance;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import com.github.auties00.smalt.testkit.harness.Corpus;
import com.github.auties00.smalt.testkit.harness.Json;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import javax.imageio.ImageIO;
import java.awt.Rectangle;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;
import java.util.stream.Stream;

/**
 * WebVTT cues are drawn where Chrome draws them, with the same font, and never over each other. Every cue has a color
 * of its own, so that the place of its ink is read from the picture.
 */
@Tag("harness")
@Tag("harness-players")
@DisplayName("Players: the place of cues")
class CueTest {
    private static final int WIDTH = 640;
    private static final int HEIGHT = 360;

    /** The size of the text in a browser: 5vh, the rendering section of WebVTT (7.4). */
    private static final double SIZE = 0.05;

    /**
     * How far an edge of the ink may be from Chrome's, in pixels: Chrome puts lines and glyphs on whole pixels, Smalt
     * the block, which is up to a pixel each for the block and the glyph, and the smooth edge of a glyph one more.
     */
    private static final int TOLERANCE = 3;

    /** The color classes of WebVTT (5.1) that no picture of the test content holds. */
    private static final String[] COLORS = {"red", "lime", "blue", "yellow", "cyan", "magenta"};

    /**
     * A page of cues shown together. None is in a region: Chrome draws no regions.
     *
     * @param cues settings and text of each, separated by a bar
     */
    private record Page(List<String> cues) {
        String settings(int cue) {
            return cues.get(cue).substring(0, cues.get(cue).indexOf('|'));
        }

        String text(int cue) {
            return "<c." + COLORS[cue] + ">" + cues.get(cue).substring(cues.get(cue).indexOf('|') + 1) + "</c>";
        }

        String file() {
            var text = new StringBuilder("WEBVTT\n\n");
            for (var cue = 0; cue < cues.size(); cue++) {
                text.append("00:00.000 --> 00:01.000 ").append(settings(cue)).append('\n').append(text(cue))
                        .append("\n\n");
            }
            return text.toString();
        }
    }

    private static List<Case<Page>> cases() {
        var pages = new LinkedHashMap<String, Page>();
        pages.put("one", page("|Hamburg"));
        pages.put("two", page("|Hamburg", "|Berlin"));
        pages.put("three", page("|Hamburg", "|Berlin and", "|Cologne"));
        pages.put("two-lines", page("|Hamburg\nHarburg"));
        pages.put("two-lines-twice", page("|Hamburg\nHarburg", "|Berlin\nBernau"));
        pages.put("line-0", page("line:0|Hamburg", "line:0|Berlin"));
        pages.put("line-3", page("line:3|Hamburg"));
        pages.put("line-minus-3", page("line:-3|Hamburg"));
        pages.put("line-percent", page("line:50%|Hamburg", "line:20%|Berlin"));
        pages.put("line-end", page("line:50%,end|Hamburg", "line:80%,center|Berlin"));
        pages.put("start", page("align:start|Hamburg"));
        pages.put("end", page("align:end|Hamburg"));
        pages.put("position", page("position:20% align:start|Hamburg", "position:80% align:end line:0|Berlin"));
        pages.put("size", page("size:30% align:start|Hamburg Harburg Altona and Berlin"));
        pages.put("same-line-apart", page("position:0% align:start size:40%|Hamburg",
                "position:100% align:end size:40%|Berlin"));
        pages.put("vertical-rl", page("vertical:rl|Hamburg"));
        pages.put("vertical-lr", page("vertical:lr|Hamburg"));
        pages.put("vertical-rl-two", page("vertical:rl|Hamburg", "vertical:rl|Berlin"));
        pages.put("vertical-lr-two", page("vertical:lr|Hamburg", "vertical:lr|Berlin"));
        pages.put("vertical-rl-line", page("vertical:rl line:0|Hamburg", "vertical:rl line:0|Berlin"));
        pages.put("vertical-rl-start", page("vertical:rl align:start position:0%|Hamburg"));
        pages.put("vertical-and-horizontal", page("vertical:rl line:0|Hamburg",
                "position:0% align:start size:40%|Berlin"));
        return pages.entrySet().stream().map(page -> new Case<>("webvtt", page.getKey(), page.getValue())).toList();
    }

    private static Page page(String... cues) {
        return new Page(List.of(cues));
    }

    @TestFactory
    @DisplayName("the ink of each cue is where Chrome puts it, and no cue covers another")
    Stream<DynamicTest> places() throws Exception {
        return Check.of(CueTest.class).cases("cues", cases(), CueTest::judge);
    }

    private static void judge(Page page, CaseRun run) throws Exception {
        var font = Files.readAllBytes(Conformance.vector("smalt-render-regular.ttf"));
        var chrome = chrome(page, font, run);
        var smalt = smalt(page, font);
        run.measure("chrome", chrome.toString());
        run.measure("smalt", smalt.toString());
        for (var cue = 0; cue < page.cues().size(); cue++) {
            var name = COLORS[cue] + " cue \"" + page.cues().get(cue).replace('\n', '/') + "\"";
            var expected = chrome.get(cue);
            var found = smalt.get(cue);
            if (expected.isEmpty()) {
                throw new IllegalStateException("Chrome drew no " + name);
            }
            if (found.isEmpty()) {
                run.expect("drawn", false, name + " is not drawn; Chrome draws it at " + text(expected));
                continue;
            }
            run.checked("drawn");
            // Smalt sets the letters of a column upright and says so (core's README), Chrome lays them on their side as
            // CSS does: the same column in the same place has another width and length, and the same center
            var off = page.settings(cue).contains("vertical") ? Math.max(Math.abs(expected.getCenterX()
                    - found.getCenterX()), Math.abs(expected.getCenterY() - found.getCenterY()))
                    : Math.max(Math.max(Math.abs(expected.x - found.x), Math.abs(expected.y - found.y)), Math.max(
                    Math.abs(expected.x + expected.width - found.x - found.width),
                    Math.abs(expected.y + expected.height - found.y - found.height)));
            run.expect("place", off <= TOLERANCE, name + " is at " + text(found) + ", in Chrome at " + text(expected));
            for (var other = 0; other < cue; other++) {
                if (expected.intersects(chrome.get(other))) {
                    throw new IllegalStateException("Chrome draws cue " + cue + " over cue " + other);
                }
                run.expect("overlap", !found.intersects(smalt.get(other)), name + " at " + text(found)
                        + " is drawn over the " + COLORS[other] + " one at " + text(smalt.get(other)));
            }
        }
    }

    private static String text(Rectangle box) {
        return box.x + "," + box.y + " to " + (box.x + box.width) + "," + (box.y + box.height);
    }

    private static List<Rectangle> chrome(Page page, byte[] font, CaseRun run) throws Exception {
        var files = Map.of("cues.html", resource("cues.html"), "font.ttf", font, "cues.vtt",
                page.file().getBytes(StandardCharsets.UTF_8), "pictures.mp4", Files.readAllBytes(Corpus.file(
                        Content.pictures("mp4", 1, "-c:v", "libx264", "-pix_fmt", "yuv420p"))));
        var site = Player.origin().mount((name, query) -> files.containsKey(name) ? Published.Body.of(files.get(name))
                : null);
        var browser = Browser.shared();
        run.measure("judge", browser.version());
        try (var opened = browser.open(site.address() + "cues.html")) {
            var active = opened.call(Duration.ofSeconds(30), "shown");
            if (((Json.Num) active).value() != page.cues().size()) {
                throw new IllegalStateException("Chrome shows " + active + " cues of " + page.cues().size());
            }
            var picture = ImageIO.read(new ByteArrayInputStream(opened.screenshot(0, 0, WIDTH, HEIGHT)));
            return boxes(page.cues().size(), index -> picture.getRGB(index % WIDTH, index / WIDTH));
        }
    }

    private static byte[] resource(String name) throws Exception {
        try (var resource = CueTest.class.getResourceAsStream(name)) {
            return resource.readAllBytes();
        }
    }

    private static List<Rectangle> smalt(Page page, byte[] font) throws Exception {
        // a browser has no margins and draws no outline
        var style = SubtitleStyle.builder(SubtitleFont.of(font)).size(SIZE).outline(0).margins(0, 0).build();
        var renderer = SubtitleRenderer.create(style, SubtitleMarkup.WEBVTT, "WEBVTT\n"
                .getBytes(StandardCharsets.UTF_8), List.of());
        var cues = new ArrayList<SubtitleCue>();
        for (var cue = 0; cue < page.cues().size(); cue++) {
            cues.add(new SubtitleCue(0, 1_000_000, page.text(cue), "", page.settings(cue)));
        }
        var bitmaps = renderer.render(cues, 500_000, WIDTH, HEIGHT);
        var ink = new ArrayList<Rectangle>();
        for (var cue = 0; cue < cues.size(); cue++) {
            ink.add(new Rectangle());
        }
        for (var bitmap : bitmaps) {
            var picture = bitmap.picture();
            var boxes = boxes(cues.size(), picture.width(), picture.height(), index -> {
                var at = index * 4;
                var pixels = picture.pixels();
                var alpha = pixels[at + 3] & 0xFF;
                // over black, as the picture of the browser holds it
                return ((pixels[at] & 0xFF) * alpha / 255) << 16 | ((pixels[at + 1] & 0xFF) * alpha / 255) << 8
                        | (pixels[at + 2] & 0xFF) * alpha / 255;
            });
            for (var cue = 0; cue < cues.size(); cue++) {
                var box = boxes.get(cue);
                if (!box.isEmpty()) {
                    box.translate(bitmap.x(), bitmap.y());
                    ink.set(cue, ink.get(cue).isEmpty() ? box : ink.get(cue).union(box));
                }
            }
        }
        return ink;
    }

    private static List<Rectangle> boxes(int cues, IntUnaryOperator pixels) {
        return boxes(cues, WIDTH, HEIGHT, pixels);
    }

    /** Returns the box of the ink of each color: the pixels at least half covered. */
    private static List<Rectangle> boxes(int cues, int width, int height, IntUnaryOperator pixels) {
        var boxes = new ArrayList<Rectangle>();
        for (var cue = 0; cue < cues; cue++) {
            var wanted = switch (COLORS[cue]) {
                case "red" -> 0xFF0000;
                case "lime" -> 0x00FF00;
                case "blue" -> 0x0000FF;
                case "yellow" -> 0xFFFF00;
                case "cyan" -> 0x00FFFF;
                case "magenta" -> 0xFF00FF;
                default -> throw new AssertionError(COLORS[cue]);
            };
            var box = new Rectangle();
            for (var index = 0; index < width * height; index++) {
                var pixel = pixels.applyAsInt(index);
                var matches = true;
                for (var shift = 0; shift <= 16; shift += 8) {
                    var has = pixel >> shift & 0xFF;
                    matches &= (wanted >> shift & 0xFF) == 0 ? has < 64 : has >= 128;
                }
                if (matches) {
                    var point = new Rectangle(index % width, index / width, 1, 1);
                    box = box.isEmpty() ? point : box.union(point);
                }
            }
            boxes.add(box);
        }
        return boxes;
    }
}

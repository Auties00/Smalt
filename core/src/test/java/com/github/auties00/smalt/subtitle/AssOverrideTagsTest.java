package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.container.subtitle.AssDemuxer;
import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Draws ASS scripts with the synthetic "Smalt Render" fonts and checks what the override tags of the ASS
 * specification (and libass's extensions) do to the pixels: a tag without an argument restores the style's value,
 * arguments out of range fall back to the style, the first {@code \pos}, {@code \move}, {@code \org}, {@code \an},
 * {@code \a} and {@code \fad} of an event wins, {@code \t} animates with each of its argument forms, karaoke fills
 * with the secondary color and {@code \kt} sets a syllable's start, drawings take a baseline offset and a scale,
 * vector clips cut the text, the escapes {@code \h}, {@code \n} and {@code \N} break or join lines by the wrap style,
 * the {@code Banner} and {@code Scroll} effects move the text, the opaque box styles paint behind it, and events
 * that collide stack without overlapping.
 */
@DisplayName("ASS override tags")
class AssOverrideTagsTest {
    static final int WIDTH = 384;
    static final int HEIGHT = 288;
    static final int BACKGROUND = 0x303030;

    static final String STYLE_FORMAT = "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, "
            + "OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, "
            + "BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding";

    /** White text, red secondary, blue outline, green shadow; a 2-pixel border and shadow, bottom center. */
    static final String DEFAULT_STYLE = "Style: Default,Smalt Render,36,&H00FFFFFF,&H000000FF,&H00FF0000,"
            + "&H0000FF00,0,0,0,0,100,100,0,0,1,2,2,2,20,20,20,1";

    static final String OTHER_STYLE = "Style: Other,Smalt Render,20,&H0000FFFF,&H000000FF,&H00000000,"
            + "&H00000000,1,0,0,0,100,100,0,0,1,0,0,8,10,10,10,1";

    private static SubtitleFont regular;
    private static SubtitleFont bold;

    static synchronized List<SubtitleFont> fonts() throws IOException, MediaException {
        if (regular == null) {
            regular = SubtitleFont.of(Files.readAllBytes(Conformance.vector("smalt-render-regular.ttf")));
            bold = SubtitleFont.of(Files.readAllBytes(Conformance.vector("smalt-render-bold.ttf")));
        }
        return List.of(regular, bold);
    }

    static String script(String info, String... events) {
        var text = new StringBuilder("[Script Info]\nScriptType: v4.00+\nPlayResX: 384\nPlayResY: 288\n")
                .append(info).append("\n[V4+ Styles]\n").append(STYLE_FORMAT).append('\n').append(DEFAULT_STYLE)
                .append('\n').append(OTHER_STYLE).append("\n\n[Events]\nFormat: Layer, Start, End, Style, Name, "
                        + "MarginL, MarginR, MarginV, Effect, Text\n");
        for (var event : events) {
            text.append(event.startsWith("Dialogue:") ? event : dialogue(event)).append('\n');
        }
        return text.toString();
    }

    static String dialogue(String text) {
        return "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,," + text;
    }

    /** One renderer over one script, drawn at several times. */
    record Scene(SubtitleRenderer renderer, List<SubtitleCue> cues) {
        static Scene of(String script) throws Exception {
            var data = script.getBytes(StandardCharsets.UTF_8);
            byte[] header;
            try (var demuxer = new AssDemuxer(MediaSource.of(data))) {
                header = demuxer.tracks().getFirst().codecConfig().orElseThrow();
            }
            var fonts = fonts();
            var renderer = SubtitleRenderer.create(SubtitleStyle.of(fonts.getFirst()), SubtitleMarkup.ASS, header,
                    fonts);
            return new Scene(renderer, Subtitles.read(MediaSource.of(data)));
        }

        Frame at(long millis) throws MediaException {
            return Frame.of(renderer.render(cues, millis * 1000, WIDTH, HEIGHT));
        }

        List<SubtitleBitmap> bitmaps(long millis) throws MediaException {
            return renderer.render(cues, millis * 1000, WIDTH, HEIGHT);
        }
    }

    /** The drawn cues composited over a gray frame, as 0xRRGGBB values. */
    record Frame(int[] rgb) {
        static Frame of(List<SubtitleBitmap> bitmaps) {
            var frame = new double[WIDTH * HEIGHT * 3];
            for (var index = 0; index < WIDTH * HEIGHT; index++) {
                frame[3 * index] = frame[3 * index + 1] = frame[3 * index + 2] = BACKGROUND & 0xFF;
            }
            for (var bitmap : bitmaps) {
                var picture = bitmap.picture();
                var pixels = picture.pixels();
                for (var y = 0; y < picture.height(); y++) {
                    for (var x = 0; x < picture.width(); x++) {
                        var frameX = x + bitmap.x();
                        var frameY = y + bitmap.y();
                        if (frameX < 0 || frameY < 0 || frameX >= WIDTH || frameY >= HEIGHT) {
                            continue;
                        }
                        var at = y * picture.stride() + 4 * x;
                        var alpha = (pixels[at + 3] & 0xFF) / 255.0;
                        for (var channel = 0; channel < 3; channel++) {
                            var to = (frameY * WIDTH + frameX) * 3 + channel;
                            frame[to] = (pixels[at + channel] & 0xFF) * alpha + frame[to] * (1 - alpha);
                        }
                    }
                }
            }
            var rgb = new int[WIDTH * HEIGHT];
            for (var index = 0; index < rgb.length; index++) {
                rgb[index] = (int) Math.round(frame[3 * index]) << 16 | (int) Math.round(frame[3 * index + 1]) << 8
                        | (int) Math.round(frame[3 * index + 2]);
            }
            return new Frame(rgb);
        }

        /** {@return the box of the pixels that differ from the background: x0, y0, x1, y1 inclusive, or null} */
        int[] box() {
            int x0 = WIDTH, y0 = HEIGHT, x1 = -1, y1 = -1;
            for (var y = 0; y < HEIGHT; y++) {
                for (var x = 0; x < WIDTH; x++) {
                    if (rgb[y * WIDTH + x] != BACKGROUND) {
                        x0 = Math.min(x0, x);
                        y0 = Math.min(y0, y);
                        x1 = Math.max(x1, x);
                        y1 = Math.max(y1, y);
                    }
                }
            }
            return x1 < 0 ? null : new int[]{x0, y0, x1, y1};
        }

        /** {@return how many pixels are within a small distance of a color} */
        int count(int color) {
            var count = 0;
            for (var value : rgb) {
                var distance = Math.abs((value >> 16 & 0xFF) - (color >> 16 & 0xFF))
                        + Math.abs((value >> 8 & 0xFF) - (color >> 8 & 0xFF)) + Math.abs((value & 0xFF) - (color & 0xFF));
                if (distance < 48) {
                    count++;
                }
            }
            return count;
        }

        int width() {
            var box = box();
            return box == null ? 0 : box[2] - box[0] + 1;
        }

        int height() {
            var box = box();
            return box == null ? 0 : box[3] - box[1] + 1;
        }

        boolean blank() {
            return box() == null;
        }

        boolean same(Frame other) {
            return Arrays.equals(rgb, other.rgb);
        }
    }

    static Frame draw(String text) throws Exception {
        return draw(text, 500);
    }

    static Frame draw(String text, long millis) throws Exception {
        return Scene.of(script("", text)).at(millis);
    }

    static final int WHITE = 0xFFFFFF;
    static final int RED = 0xFF0000;
    static final int GREEN = 0x00FF00;
    static final int BLUE = 0x0000FF;

    @Nested
    @DisplayName("tags without an argument")
    class Resets {
        @ParameterizedTest(name = "\\{0}")
        @ValueSource(strings = {"xbord6", "ybord6", "xshad5", "yshad5", "fax0.4", "fay0.2", "blur2", "fscx150",
                "fscy150", "fsp8", "fs60", "bord6", "frx40", "fry40", "frz20", "fr20", "1c&H0000FF&", "c&H0000FF&",
                "3c&H00FFFF&", "4c&HFF00FF&", "1a&HA0&", "3a&HFF&", "4a&HFF&", "alpha&H80&", "be3", "b1", "i1", "s1",
                "u1", "shad6"})
        @DisplayName("restore the style's value")
        void reset(String tag) throws Exception {
            var plain = draw("{\\an5}Hamburg");
            var name = tag.replaceAll("[-0-9.&H].*$", "");
            if (tag.startsWith("1") || tag.startsWith("3") || tag.startsWith("4")) {
                name = tag.substring(0, 2);
            }
            assertFalse(plain.same(draw("{\\an5\\" + tag + "}Hamburg")), tag + " changes the drawing");
            assertTrue(plain.same(draw("{\\an5\\" + tag + "\\" + name + "}Hamburg")), tag + " is reset by \\" + name);
        }

        @Test
        @DisplayName("restore the style's scale with \\fsc, the style's font with \\fn and \\fn0, and its pbo")
        void others() throws Exception {
            var plain = draw("{\\an5}Hamburg");
            assertTrue(plain.same(draw("{\\an5\\fscx150\\fscy50\\fsc}Hamburg")));
            assertTrue(plain.same(draw("{\\an5\\fnNo Such Font\\fn}Hamburg")));
            assertTrue(plain.same(draw("{\\an5\\fnNo Such Font\\fn0}Hamburg")));
            assertTrue(plain.same(draw("{\\an5\\fe0}Hamburg")), "the encoding does not change Latin text");
            assertTrue(plain.same(draw("{\\an5\\fe0\\fe}Hamburg")));
            var drawing = draw("{\\an7\\pos(50,50)\\p1}m 0 0 l 40 0 40 40 0 40{\\p0}");
            assertTrue(drawing.same(draw("{\\an7\\pos(50,50)\\pbo20\\pbo\\p1}m 0 0 l 40 0 40 40 0 40{\\p0}")));
            assertTrue(plain.same(draw("{\\an5\\fs0}Hamburg")), "a size of 0 is the style's size");
            assertTrue(plain.same(draw("{\\an5\\b2}Hamburg")), "a weight of 2 is invalid");
            assertTrue(plain.same(draw("{\\an5\\i5}Hamburg")));
            assertTrue(plain.same(draw("{\\an5\\s7}Hamburg")));
            assertTrue(plain.same(draw("{\\an5\\u7}Hamburg")));
            assertTrue(plain.same(draw("{\\an5\\be-3}Hamburg")), "a negative edge blur is none");
            assertTrue(plain.same(draw("{\\an5\\}Hamburg")), "an empty tag is ignored");
            assertTrue(plain.same(draw("{\\an5\\zz12}Hamburg")), "an unknown tag is ignored");
            assertTrue(plain.same(draw("{\\an5\\  bord2}Hamburg")), "blanks after the backslash are skipped");
            assertTrue(plain.same(draw("{\\an5\\c&HFFFFFF&}Hamburg")));
            assertTrue(plain.same(draw("{\\an5\\c&HFFFFFF}Hamburg")), "the closing ampersand is optional");
        }

        @Test
        @DisplayName("scale relative sizes from the current size")
        void relativeSize() throws Exception {
            var plain = draw("{\\an5}Hamburg");
            var larger = draw("{\\an5\\fs+5}Hamburg");
            var smaller = draw("{\\an5\\fs-5}Hamburg");
            assertTrue(larger.height() > plain.height(), larger.height() + " > " + plain.height());
            assertTrue(smaller.height() < plain.height(), smaller.height() + " < " + plain.height());
        }

        @Test
        @DisplayName("fall back to the track's wrap style with \\q and an out of range \\q")
        void wrapStyle() throws Exception {
            var text = "the quick brown fox jumps over the lazy dog again and again";
            var wrapped = draw("{\\an5}" + text);
            var unwrapped = draw("{\\an5\\q2}" + text);
            assertTrue(unwrapped.height() < wrapped.height(), "\\q2 keeps one line");
            assertTrue(wrapped.same(draw("{\\an5\\q2\\q}" + text)));
            assertTrue(wrapped.same(draw("{\\an5\\q9}" + text)));
        }

        @Test
        @DisplayName("restore the style's secondary color and alpha with \\2c and \\2a")
        void secondary() throws Exception {
            var karaoke = draw("{\\an5\\k500}AB{\\k500}CD", 100);
            assertTrue(karaoke.count(RED) > 0, "the syllable to come is in the secondary color");
            var green = draw("{\\an5\\2c&H00FF00&\\k500}AB{\\k500}CD", 100);
            assertTrue(green.count(GREEN) > karaoke.count(GREEN));
            assertEquals(0, green.count(RED));
            assertTrue(karaoke.same(draw("{\\an5\\2c&H00FF00&\\2c\\k500}AB{\\k500}CD", 100)));
            var hidden = draw("{\\an5\\2a&HFF&\\k500}AB{\\k500}CD", 100);
            assertEquals(0, hidden.count(RED));
            assertTrue(karaoke.same(draw("{\\an5\\2a&HFF&\\2a\\k500}AB{\\k500}CD", 100)));
        }
    }

    @Nested
    @DisplayName("placement")
    class Placement {
        @Test
        @DisplayName("keeps the first \\pos or \\move and ignores those of the wrong arity")
        void firstPositionWins() throws Exception {
            var placed = draw("{\\an7\\pos(40,40)}Hamburg");
            assertEquals(40, placed.box()[0], 2, Arrays.toString(placed.box()));
            assertEquals(40, placed.box()[1], 3, Arrays.toString(placed.box()));
            assertTrue(placed.same(draw("{\\an7\\pos(40,40)\\pos(200,200)}Hamburg")));
            assertTrue(placed.same(draw("{\\an7\\pos(40,40)\\move(200,200,300,200)}Hamburg")));
            assertTrue(placed.same(draw("{\\an7\\pos(1)\\pos(40,40)}Hamburg")));
            assertTrue(placed.same(draw("{\\an7\\move(1,2,3)\\pos(40,40)}Hamburg")));
            assertTrue(placed.same(draw("{\\an7\\move(40,40,300,200)\\pos(200,200)}Hamburg", 0)));
        }

        @Test
        @DisplayName("moves over the event when both times are zero and swaps reversed times")
        void moveTimes() throws Exception {
            var whole = Scene.of(script("", "{\\an7\\move(0,40,300,40,0,0)}Hamburg"));
            var explicit = Scene.of(script("", "{\\an7\\move(0,40,300,40,0,10000)}Hamburg"));
            var reversed = Scene.of(script("", "{\\an7\\move(0,40,300,40,4000,1000)}Hamburg"));
            var ordered = Scene.of(script("", "{\\an7\\move(0,40,300,40,1000,4000)}Hamburg"));
            for (var time : new long[]{0, 2500, 5000, 9000}) {
                assertTrue(whole.at(time).same(explicit.at(time)), "at " + time);
                assertTrue(reversed.at(time).same(ordered.at(time)), "at " + time);
            }
            assertEquals(0, ordered.at(500).box()[0]);
            assertEquals(100, ordered.at(2000).box()[0], 1);
            assertEquals(300, ordered.at(6000).box()[0], 1);
        }

        @Test
        @DisplayName("keeps the first alignment of \\an and of the legacy \\a, and falls back on an invalid one")
        void alignment() throws Exception {
            var top = draw("{\\an8}Hamburg");
            assertTrue(top.box()[1] < HEIGHT / 3);
            assertTrue(top.same(draw("{\\an8\\an2}Hamburg")));
            assertTrue(top.same(draw("{\\a6}Hamburg")), "\\a6 is top center");
            assertTrue(top.same(draw("{\\a6\\an2}Hamburg")));
            assertTrue(top.same(draw("{\\an8\\a1}Hamburg")));
            var plain = draw("Hamburg");
            assertTrue(plain.same(draw("{\\an0}Hamburg")));
            assertTrue(plain.same(draw("{\\a0}Hamburg")));
            assertTrue(plain.same(draw("{\\a12}Hamburg")));
            var middleLeft = draw("{\\a9}Hamburg");
            assertTrue(middleLeft.same(draw("{\\an4}Hamburg")), "\\a9 is middle left");
            assertTrue(draw("{\\a4}Hamburg").same(draw("{\\an7}Hamburg")), "\\a4 is \\a5, top left, in libass");
            var middle = draw("{\\a10}Hamburg");
            assertTrue(middle.same(draw("{\\an5}Hamburg")));
            var right = draw("{\\a3}Hamburg");
            assertTrue(right.same(draw("{\\an3}Hamburg")));
        }

        @Test
        @DisplayName("keeps the first \\org and ignores one of the wrong arity")
        void origin() throws Exception {
            var turned = draw("{\\an7\\pos(100,100)\\org(0,0)\\frz10}Hamburg");
            assertTrue(turned.same(draw("{\\an7\\pos(100,100)\\org(0,0)\\org(300,300)\\frz10}Hamburg")));
            assertTrue(turned.same(draw("{\\an7\\pos(100,100)\\org(5)\\org(0,0)\\frz10}Hamburg")));
            assertFalse(turned.same(draw("{\\an7\\pos(100,100)\\frz10}Hamburg")));
        }

        @Test
        @DisplayName("takes the event's margins over the style's")
        void margins() throws Exception {
            var plain = draw("{\\an1}Hamburg");
            var shifted = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,60,70,50,,{\\an1}Hamburg"))
                    .at(500);
            assertEquals(plain.box()[0] + 40, shifted.box()[0]);
            assertEquals(plain.box()[3] - 30, shifted.box()[3]);
            var right = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,70,0,,{\\an3}Hamburg"))
                    .at(500);
            assertEquals(draw("{\\an3}Hamburg").box()[2] - 50, right.box()[2]);
        }

        @Test
        @DisplayName("lays out in LayoutRes units and derives a missing PlayRes dimension")
        void resolutions() throws Exception {
            var plain = Scene.of(script("", "{\\an5}Hamburg")).at(500);
            var layout = Scene.of(script("LayoutResX: 768\nLayoutResY: 576\n", "{\\an5}Hamburg")).at(500);
            assertNotNull(layout.box());
            var onlyX = Scene.of(script("", "{\\an5}Hamburg").replace("PlayResY: 288\n", "")).at(500);
            assertTrue(plain.same(onlyX), "a PlayResY of 3/4 PlayResX");
            var onlyY = Scene.of(script("", "{\\an5}Hamburg").replace("PlayResX: 384\n", "")).at(500);
            assertTrue(plain.same(onlyY), "a PlayResX of 4/3 PlayResY");
            var wide = Scene.of(script("", "{\\an5}Hamburg").replace("PlayResX: 384\nPlayResY: 288\n",
                    "PlayResX: 1280\n")).at(500);
            var tall = Scene.of(script("", "{\\an5}Hamburg").replace("PlayResX: 384\nPlayResY: 288\n",
                    "PlayResY: 1024\n")).at(500);
            assertTrue(wide.same(tall), "1280 pairs with 1024");
        }
    }

    @Nested
    @DisplayName("animation")
    class Animation {
        @Test
        @DisplayName("fades with \\fad and \\fade, keeping the first")
        void fades() throws Exception {
            var fade = Scene.of(script("", "{\\an5\\fade(255,0,128,1000,2000,6000,8000)}Hamburg"));
            var full = draw("{\\an5}Hamburg");
            assertTrue(fade.at(500).blank(), "before the fade in");
            var rising = fade.at(1500);
            assertFalse(rising.blank());
            assertFalse(rising.same(full));
            assertTrue(fade.at(3000).same(full));
            var falling = fade.at(7000);
            assertFalse(falling.blank());
            assertFalse(falling.same(full));
            assertFalse(fade.at(9000).same(full), "a3 is 128, half visible after the fade out");
            assertFalse(fade.at(9000).blank());
            var fad = Scene.of(script("", "{\\an5\\fad(1000,1000)\\fade(255,0,255,0,10,20,30)}Hamburg"));
            var fadOnly = Scene.of(script("", "{\\an5\\fad(1000,1000)}Hamburg"));
            for (var time : new long[]{100, 5000, 9500}) {
                assertTrue(fad.at(time).same(fadOnly.at(time)), "the first fade wins at " + time);
            }
            assertTrue(full.same(draw("{\\an5\\fade(1,2,3)}Hamburg")), "a fade of 3 arguments is ignored");
        }

        @Test
        @DisplayName("animates \\t with times and acceleration, without times, and with acceleration only")
        void transforms() throws Exception {
            var plain = draw("{\\an5}Hamburg");
            var bordered = draw("{\\an5\\bord6}Hamburg");
            var whole = Scene.of(script("", "{\\an5\\t(\\bord6)}Hamburg"));
            assertTrue(whole.at(0).same(plain));
            assertFalse(whole.at(5000).same(plain));
            assertFalse(whole.at(5000).same(bordered));
            var accelerated = Scene.of(script("", "{\\an5\\t(3,\\bord6)}Hamburg"));
            assertFalse(accelerated.at(5000).same(whole.at(5000)), "an acceleration changes the progress");
            var timed = Scene.of(script("", "{\\an5\\t(0,2000,\\bord6)}Hamburg"));
            assertTrue(timed.at(3000).same(bordered));
            var easing = Scene.of(script("", "{\\an5\\t(1000,2000,0.5,\\bord6)}Hamburg"));
            assertTrue(easing.at(500).same(plain));
            assertTrue(easing.at(2500).same(bordered));
            assertTrue(plain.same(draw("{\\an5\\t(0,1000)}Hamburg", 2000)), "\\t without tags changes nothing");
            assertTrue(plain.same(draw("{\\an5\\t(0,1000,1,2,\\bord6)}Hamburg", 2000)), "too many arguments");
            var colored = Scene.of(script("", "{\\an5\\t(0,1000,\\1c&H0000FF&\\2c&H00FF00&\\1a&H80&\\2a&H80&"
                    + "\\3a&H80&\\4a&H80&\\alpha&H40&)}Hamburg"));
            assertTrue(colored.at(2000).count(RED) > 0 || colored.at(2000).count(0x7F0000) > 0
                    || !colored.at(2000).same(plain));
        }

        @Test
        @DisplayName("knows which events draw differently over time")
        void animated() throws Exception {
            var scene = Scene.of(script("", "{\\an5}still", "{\\t(\\bord5)}t", "{\\move(1,2,3,4)}m",
                    "{\\fad(1,1)}f", "{\\k10}k", "{\\K10}K", "{\\an5\\bord2}plain tags",
                    "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Banner;5,banner", "{\\t (\\bord5)}spaced"));
            var flags = new ArrayList<Boolean>();
            for (var cue : scene.cues()) {
                flags.add(scene.renderer().isAnimated(cue));
            }
            assertEquals(List.of(false, true, true, true, true, true, false, true, true), flags);
        }
    }

    @Nested
    @DisplayName("karaoke")
    class Karaoke {
        @Test
        @DisplayName("starts a syllable at the time \\kt gives it")
        void kt() throws Exception {
            var plain = Scene.of(script("", "{\\an5\\k100}AB{\\k100}CD"));
            var same = Scene.of(script("", "{\\an5\\k100}AB{\\kt100\\k100}CD"));
            var early = Scene.of(script("", "{\\an5\\k100}AB{\\kt50\\k100}CD"));
            for (var time : new long[]{300, 700, 1200}) {
                assertTrue(plain.at(time).same(same.at(time)), "at " + time);
            }
            assertTrue(plain.at(300).same(early.at(300)));
            assertFalse(plain.at(700).same(early.at(700)), "CD starts at 500 ms");
            assertTrue(early.at(700).count(RED) < plain.at(700).count(RED));
        }

        @Test
        @DisplayName("grows the fill over time when the line is turned upside down")
        void upsideDown() throws Exception {
            var scene = Scene.of(script("", "{\\an5\\frz180\\kf100}Hamburg"));
            var early = scene.at(250);
            var late = scene.at(750);
            assertTrue(early.count(WHITE) < late.count(WHITE), early.count(WHITE) + " < " + late.count(WHITE));
            assertTrue(early.count(RED) > late.count(RED));
        }

        @Test
        @DisplayName("hides the outline of a \\ko syllable until it starts")
        void outline() throws Exception {
            var scene = Scene.of(script("", "{\\an5\\bord4\\ko100}AB{\\ko100}CD"));
            var before = scene.at(500);
            var after = scene.at(1500);
            assertTrue(before.count(BLUE) < after.count(BLUE), before.count(BLUE) + " < " + after.count(BLUE));
            var zero = Scene.of(script("", "{\\an5\\bord4\\ko0}AB")).at(0);
            assertTrue(zero.count(BLUE) > 0, "a syllable of no duration shows its outline at once");
        }
    }

    @Nested
    @DisplayName("drawings and clips")
    class Drawings {
        @Test
        @DisplayName("lowers a drawing by its baseline offset and scales its coordinates by \\p")
        void drawing() throws Exception {
            var square = draw("{\\an7\\pos(50,50)\\bord0\\shad0\\p1}m 0 0 l 40 0 40 40 0 40{\\p0}");
            assertArrayEquals(new int[]{50, 50, 89, 89}, square.box(), Arrays.toString(square.box()));
            var half = draw("{\\an7\\pos(50,50)\\bord0\\shad0\\p2}m 0 0 l 40 0 40 40 0 40{\\p0}");
            assertArrayEquals(new int[]{50, 50, 69, 69}, half.box(), Arrays.toString(half.box()));
            var huge = draw("{\\an7\\pos(50,50)\\bord0\\shad0\\p40}m 0 0 l 40 0 40 40 0 40{\\p0}");
            assertTrue(huge.blank() || huge.width() <= 2, "a scale past 2^30 draws nothing visible");
            var negative = draw("{\\an7\\pos(50,50)\\bord0\\shad0\\p-1}m 0 0 l 40 0 40 40 0 40");
            assertFalse(negative.same(square), "\\p-1 is not a drawing");
            var empty = draw("{\\an7\\pos(50,50)\\p1}m 10 10{\\p0}");
            assertTrue(empty.blank(), "a drawing of one point is empty");
        }

        @Test
        @DisplayName("parses every drawing command, with implicit repetitions and missing coordinates")
        void commands() throws Exception {
            var spline = draw("{\\an7\\pos(20,20)\\p1\\bord0\\shad0}m 0 0 s 80 0 80 80 0 80 p 0 40 20 20 c");
            assertNotNull(spline.box());
            var curves = draw("{\\an7\\pos(20,20)\\p1\\bord0\\shad0}m 0 0 b 40 0 40 40 0 40 b 0 0 0 0");
            assertNotNull(curves.box());
            assertTrue(draw("{\\an7\\pos(20,20)\\p1\\bord0\\shad0}n 5 5 m 0 0 l 30 0 30 30").blank(),
                    "a drawing that starts with n draws nothing");
            var moves = draw("{\\an7\\pos(20,20)\\p1\\bord0\\shad0}m x m 0 0 l 30 0 30 30 m 50 50 n 60 60 l 90 50"
                    + " 90 90 l 50");
            assertNotNull(moves.box());
            assertTrue(moves.width() >= 80, Arrays.toString(moves.box()));
            var garbage = draw("{\\an7\\pos(20,20)\\p1\\bord0\\shad0}m 0 0 l 30 0 x 30 30 l 0 30 s 1 2");
            assertNotNull(garbage.box());
            var lone = draw("{\\an7\\pos(20,20)\\p1\\bord0\\shad0}s 1 2 3 4 5 6");
            assertTrue(lone.blank(), "a spline without a move draws nothing");
            var decimals = draw("{\\an7\\pos(20,20)\\p1\\bord0\\shad0}m 0 0 l 4e1 0 40.5 4E+1 -0.0 40");
            assertNotNull(decimals.box());
        }

        @Test
        @DisplayName("cuts text with vector clips, scaled or not, and the inverse of rectangle and vector clips")
        void clips() throws Exception {
            var plain = draw("{\\an7\\pos(20,100)\\bord0\\shad0}HHHHHHHH");
            var box = plain.box();
            var middle = (box[0] + box[2]) / 2;
            var left = draw("{\\an7\\pos(20,100)\\bord0\\shad0\\clip(m 0 0 l " + middle + " 0 " + middle
                    + " 288 0 288)}HHHHHHHH");
            assertTrue(left.box()[2] <= middle && left.box()[2] > box[0], Arrays.toString(left.box()));
            var scaled = draw("{\\an7\\pos(20,100)\\bord0\\shad0\\clip(2,m 0 0 l " + 2 * middle + " 0 " + 2 * middle
                    + " 576 0 576)}HHHHHHHH");
            assertTrue(scaled.same(left), "a clip at scale 2 has coordinates twice as large");
            var inverse = draw("{\\an7\\pos(20,100)\\bord0\\shad0\\iclip(m 0 0 l " + middle + " 0 " + middle
                    + " 288 0 288)}HHHHHHHH");
            assertTrue(inverse.box()[0] >= middle - 1, Arrays.toString(inverse.box()));
            var first = draw("{\\an7\\pos(20,100)\\bord0\\shad0\\clip(m 0 0 l " + middle + " 0 " + middle
                    + " 288 0 288)\\clip(m 0 0 l 1 0 1 1)}HHHHHHHH");
            assertTrue(first.same(left), "the first vector clip is kept");
            var rect = draw("{\\an7\\pos(20,100)\\bord0\\shad0\\iclip(0,0," + middle + ",288)}HHHHHHHH");
            assertTrue(rect.box()[0] >= middle - 1, Arrays.toString(rect.box()));
            var none = draw("{\\an7\\pos(20,100)\\bord0\\shad0\\clip(1,2,3)}HHHHHHHH");
            assertTrue(none.same(plain), "a clip of three arguments is ignored");
            var scaleZero = draw("{\\an7\\pos(20,100)\\bord0\\shad0\\clip(0,m 0 0 l 384 0 384 288 0 288)}HHHHHHHH");
            assertNotNull(scaleZero);
        }
    }

    @Nested
    @DisplayName("text")
    class Text {
        @Test
        @DisplayName("breaks lines at \\N always and at \\n only under wrap style 2, and keeps \\h as a space")
        void escapes() throws Exception {
            var one = draw("{\\an5}AB CD");
            var hard = draw("{\\an5}AB\\NCD");
            assertTrue(hard.height() > one.height());
            var soft = draw("{\\an5}AB\\nCD");
            assertTrue(soft.same(one) || soft.height() == one.height(), "\\n is a space under wrap style 0");
            var softTwo = Scene.of(script("WrapStyle: 2\n", "{\\an5}AB\\nCD")).at(500);
            assertEquals(hard.height(), softTwo.height(), "\\n breaks under wrap style 2");
            var hardSpace = draw("{\\an5}AB\\hCD");
            assertEquals(one.width(), hardSpace.width());
            var braces = draw("{\\an5}A\\{B\\}");
            assertTrue(braces.width() > draw("{\\an5}A").width());
            var tab = draw("{\\an5}AB\tCD");
            assertNotNull(tab.box());
            var trailing = draw("{\\an5}AB\\");
            assertNotNull(trailing.box());
        }

        @Test
        @DisplayName("trims spaces at the ends of lines and draws a line of spaces as nothing")
        void whitespace() throws Exception {
            var plain = draw("{\\an5}AB");
            assertTrue(plain.same(draw("{\\an5}   AB   ")));
            assertEquals(draw("{\\an5}AB\\NCD").box()[0], draw("{\\an5}AB  \\N  CD").box()[0]);
            assertTrue(draw("{\\an5}     ").blank());
            assertTrue(draw("{\\an5}\\N\\N").blank());
            assertTrue(draw("{\\an5}{\\bord0}").blank());
        }

        @Test
        @DisplayName("wraps long lines by each wrap style")
        void wrapping() throws Exception {
            var text = "aaaa bbbbbbbbbbbbbbbbbbbbbbbbbbb cc dddddddddddddddddd eeeeeeeeeeeeee ffffffffff";
            var smart = draw("{\\an5\\q0}" + text);
            var endOfLine = draw("{\\an5\\q1}" + text);
            var none = draw("{\\an5\\q2}" + text);
            var lower = draw("{\\an5\\q3}" + text);
            assertTrue(none.height() < smart.height());
            assertTrue(endOfLine.height() > none.height());
            assertTrue(lower.height() > none.height());
            var word = draw("{\\an5\\q1}" + "x".repeat(80));
            assertNotNull(word.box());
        }

        @Test
        @DisplayName("draws right-to-left text, reordered by the bidirectional algorithm unless the encoding is set")
        void bidi() throws Exception {
            var mixed = draw("{\\an5}AB \u05D0\u05D1 CD");
            assertNotNull(mixed.box());
            var forced = draw("{\\an5\\fe1}AB \u05D0\u05D1 CD");
            assertNotNull(forced.box());
            var arabic = draw("{\\an5}\u0628\u0644\u0627 1 2\u000BAB\u2029CD");
            assertNotNull(arabic.box());
        }

        @Test
        @DisplayName("synthesizes bold and italic where no face has them, and draws decorations by font metrics")
        void synthesis() throws Exception {
            var plain = draw("{\\an5\\bord0\\shad0}Hamburg");
            var black = draw("{\\an5\\bord0\\shad0\\b900}Hamburg");
            assertTrue(black.count(WHITE) > plain.count(WHITE));
            var italic = draw("{\\an5\\bord0\\shad0\\i1}Hamburg");
            assertFalse(italic.same(plain));
            var mixed = draw("{\\an5\\bord0\\shad0\\i1}Ham{\\i0} burg");
            assertNotNull(mixed.box());
            var capitals = draw("{\\an5\\bord0\\shad0}HAMBURG");
            var underline = draw("{\\an5\\bord0\\shad0\\u1}HAMBURG");
            assertTrue(underline.box()[3] > capitals.box()[3], "the underline is below the baseline");
            var strike = draw("{\\an5\\bord0\\shad0\\s1}Hamburg");
            assertEquals(plain.height(), strike.height(), "the strikeout is inside the text");
            assertTrue(strike.count(WHITE) > plain.count(WHITE));
            var light = draw("{\\an5\\bord0\\shad0\\b100}Hamburg");
            assertTrue(light.same(plain), "a weight of 100 is the regular face");
        }

        @Test
        @DisplayName("resets to a style by name with \\r and ignores an unknown name")
        void reset() throws Exception {
            var other = draw("{\\an5\\rOther}Hamburg");
            assertFalse(other.same(draw("{\\an5}Hamburg")));
            assertTrue(draw("{\\an5\\bord6\\r}Hamburg").same(draw("{\\an5}Hamburg")));
            assertNotNull(draw("{\\an5\\rNo Such Style}Hamburg").box());
        }
    }

    @Nested
    @DisplayName("effects and boxes")
    class Effects {
        @Test
        @DisplayName("scrolls a banner left to right and right to left, and scrolls up and down")
        void scrolling() throws Exception {
            var rightToLeft = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Banner;5,Banner"));
            var leftToRight = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Banner;5;1,Banner"));
            assertTrue(rightToLeft.at(1000).box()[0] < rightToLeft.at(500).box()[0], "moves left");
            assertTrue(leftToRight.at(1000).box()[0] > leftToRight.at(500).box()[0], "moves right");
            var up = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Scroll up;40;250;10,Up"));
            var down = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Scroll down;250;40;10,"
                    + "Down"));
            assertTrue(up.at(1500).box()[1] < up.at(1000).box()[1], "moves up");
            assertTrue(down.at(1500).box()[1] > down.at(1000).box()[1], "moves down");
            var incomplete = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Scroll up;40,Up"));
            assertTrue(incomplete.at(1000).same(incomplete.at(2000)), "a scroll without its delay stays");
            var bare = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Banner;,Bare"));
            assertNotNull(bare.at(100).box(), "a banner without a delay moves a pixel a millisecond");
            assertTrue(bare.at(100).box()[0] < bare.at(50).box()[0]);
            var unknown = Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Karaoke,Text"));
            assertTrue(unknown.at(500).same(draw("Text")));
            var laidOut = Scene.of(script("LayoutResX: 768\nLayoutResY: 576\n",
                    "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,Banner;5,Banner"));
            assertNotNull(laidOut.at(500).box());
        }

        @Test
        @DisplayName("paints an opaque box per line with border style 3 and one box behind all lines with 4")
        void boxes() throws Exception {
            var three = Scene.of(script("", "{\\an5}AB\\NCDEFGH").replace(",1,2,2,2,20,20,20,1", ",3,2,2,2,20,20,20,1"))
                    .at(500);
            assertTrue(three.count(BLUE) > 0, "the box is in the outline color");
            var four = Scene.of(script("", "{\\an5}AB\\NCDEFGH").replace(",1,2,2,2,20,20,20,1", ",4,2,2,2,20,20,20,1"))
                    .at(500);
            assertTrue(four.count(GREEN) > 0, "the box is in the back color");
            var shadowless = Scene.of(script("", "{\\an5\\shad0\\bord0}AB").replace(",1,2,2,2,20,20,20,1",
                    ",4,2,2,2,20,20,20,1")).at(500);
            assertNotNull(shadowless.box());
            var transparent = Scene.of(script("", "{\\an5\\1a&HFF&\\bord3}AB").replace(",1,2,2,2,20,20,20,1",
                    ",3,2,2,2,20,20,20,1")).at(500);
            assertNotNull(transparent.box());
        }

        @Test
        @DisplayName("stacks colliding events without overlap and keeps a placed event where it was")
        void collisions() throws Exception {
            var scene = Scene.of(script("",
                    "Dialogue: 0,0:00:00.00,0:00:10.00,Default,,0,0,0,,first",
                    "Dialogue: 0,0:00:01.00,0:00:10.00,Default,,0,0,0,,second",
                    "Dialogue: 0,0:00:02.00,0:00:10.00,Default,,0,0,0,,third",
                    "Dialogue: 0,0:00:02.00,0:00:10.00,Default,,0,0,0,,{\\an8}top one",
                    "Dialogue: 0,0:00:02.00,0:00:10.00,Default,,0,0,0,,{\\an8}top two"));
            var alone = scene.bitmaps(500);
            var two = scene.bitmaps(1500);
            var all = scene.bitmaps(2500);
            assertEquals(1, alone.size());
            assertEquals(alone.getFirst().y(), two.getFirst().y());
            assertTrue(two.get(1).y() < two.getFirst().y());
            assertEquals(5, all.size());
            for (var a = 0; a < all.size(); a++) {
                for (var b = a + 1; b < all.size(); b++) {
                    var p = all.get(a);
                    var q = all.get(b);
                    var overlapY = p.y() < q.y() + q.picture().height() && q.y() < p.y() + p.picture().height();
                    var overlapX = p.x() < q.x() + q.picture().width() && q.x() < p.x() + p.picture().width();
                    assertFalse(overlapX && overlapY && a < 3 && b < 3, "events " + a + " and " + b + " overlap");
                }
            }
            var resized = scene.renderer().render(scene.cues(), 2_500_000, WIDTH * 2, HEIGHT * 2);
            assertEquals(5, resized.size(), "a new frame size lays out afresh");
            assertNull(Scene.of(script("", "Dialogue: 0,0:00:00.00,0:00:01.00,Default,,0,0,0,,gone")).at(5000).box());
        }
    }
}

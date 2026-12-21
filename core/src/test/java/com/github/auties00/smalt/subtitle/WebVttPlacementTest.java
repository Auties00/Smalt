package com.github.auties00.smalt.subtitle;

import com.github.auties00.smalt.testkit.Conformance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Draws WebVTT cues with the cue settings of W3C WebVTT 6.3 and checks where the renderer places them on a 400x300
 * picture (7.2, "apply WebVTT cue settings"): line numbers counted from the top and, negative, from the bottom,
 * line percentages with their alignment, positions with their alignment, sizes that narrow the cue box, and the
 * invalid values that leave the defaults; and text with control characters and other spaces.
 */
@DisplayName("WebVTT cue placement")
class WebVttPlacementTest {
    static final int WIDTH = 400;
    static final int HEIGHT = 300;

    static SubtitleStyle style() throws Exception {
        var font = SubtitleFont.of(Files.readAllBytes(Conformance.vector("smalt-render-regular.ttf")));
        return SubtitleStyle.builder(font).size(0.08).outline(0).build();
    }

    /** {@return the box of the drawn cue on the picture: x0, y0, x1, y1} */
    static int[] place(String settings, String text) throws Exception {
        var renderer = SubtitleRenderer.create(style(), SubtitleMarkup.WEBVTT);
        var bitmaps = renderer.render(List.of(new SubtitleCue(0, 1_000_000, text, "", settings)), 500_000, WIDTH,
                HEIGHT);
        assertEquals(1, bitmaps.size(), settings);
        var bitmap = bitmaps.getFirst();
        return new int[]{bitmap.x(), bitmap.y(), bitmap.x() + bitmap.picture().width(),
                bitmap.y() + bitmap.picture().height()};
    }

    static int centerY(int[] box) {
        return (box[1] + box[3]) / 2;
    }

    static int centerX(int[] box) {
        return (box[0] + box[2]) / 2;
    }

    @Test
    @DisplayName("places lines by number from the top or the bottom and by percentage with its alignment")
    void lines() throws Exception {
        var top = place("line:0", "Hamburg");
        var bottom = place("line:-1", "Hamburg");
        var defaults = place("", "Hamburg");
        assertTrue(centerY(top) < HEIGHT / 4, "line 0 is at the top");
        assertTrue(centerY(bottom) > HEIGHT * 3 / 4, "line -1 is at the bottom");
        assertTrue(centerY(defaults) > HEIGHT * 3 / 4, "the default is at the bottom");
        var middle = place("line:50%", "Hamburg");
        var middleCenter = place("line:50%,center", "Hamburg");
        var middleEnd = place("line:50%,end", "Hamburg");
        // the start of the box is at the line for start, its end for end
        assertTrue(middle[1] > middleCenter[1] && middleCenter[1] > middleEnd[1], "start, center and end alignment");
        assertTrue(Math.abs(centerY(middleCenter) - HEIGHT / 2) <= 3);
        assertTrue(place("line:1", "Hamburg")[1] > top[1], "line 1 is below line 0");
        for (var invalid : new String[]{"line:150%", "line:x", "line:1.5.5", "line:", ":0", "line:-5%"}) {
            assertEquals(centerY(defaults), centerY(place(invalid, "Hamburg")), invalid);
        }
    }

    @Test
    @DisplayName("places the cue box by its position and alignment, and narrows it by its size")
    void positions() throws Exception {
        var left = place("position:10%,line-left align:start", "Hamburg");
        var right = place("position:90%,line-right align:end", "Hamburg");
        var center = place("position:50%,center", "Hamburg");
        assertTrue(left[0] < WIDTH / 4 && centerX(left) > WIDTH / 10, java.util.Arrays.toString(left));
        assertTrue(right[2] > WIDTH * 3 / 4 && centerX(right) < WIDTH * 9 / 10, java.util.Arrays.toString(right));
        assertTrue(centerX(left) < centerX(center) && centerX(center) < centerX(right));
        assertTrue(Math.abs(centerX(center) - WIDTH / 2) <= 3);
        var defaults = place("", "Hamburg");
        for (var invalid : new String[]{"position:150%", "position:x%", "align:bogus", "size:200%", "size:x%",
                "position:", "size:50"}) {
            assertEquals(centerX(defaults), centerX(place(invalid, "Hamburg")), invalid);
        }
        var text = "the quick brown fox jumps over the lazy dog";
        var wide = place("", text);
        var narrow = place("size:40%", text);
        assertTrue(narrow[3] - narrow[1] > wide[3] - wide[1], "a narrower box wraps the text into more lines");
        var middle = place("align:middle", "Hamburg");
        assertEquals(centerX(defaults), centerX(middle));
        var leftAligned = place("align:left", "Hamburg");
        var rightAligned = place("align:right", "Hamburg");
        assertTrue(leftAligned[0] < middle[0] && middle[0] < rightAligned[0]);
        var startPosition = place("position:30% align:start", "Hamburg");
        var endPosition = place("position:70% align:end", "Hamburg");
        assertTrue(startPosition[0] < endPosition[0]);
    }

    @Test
    @DisplayName("lays a vertical cue out in columns from the right or the left edge")
    void vertical() throws Exception {
        var horizontal = place("", "Hamburg");
        var rl = place("vertical:rl", "Hamburg");
        var lr = place("vertical:lr", "Hamburg");
        // seven letters stacked: a column taller than wide, against the right edge or the left one
        assertTrue(rl[3] - rl[1] > 2 * (rl[2] - rl[0]), "a column: " + java.util.Arrays.toString(rl));
        assertTrue(horizontal[2] - horizontal[0] > horizontal[3] - horizontal[1], "a line");
        assertTrue(centerX(rl) > WIDTH * 3 / 4, "rl starts at the right edge");
        assertTrue(centerX(lr) < WIDTH / 4, "lr starts at the left edge");
        // a second line is a second column: to the left of the first for rl, to the right for lr
        var rlTwo = place("vertical:rl", "Ham\nburg");
        var lrTwo = place("vertical:lr", "Ham\nburg");
        assertTrue(rlTwo[2] - rlTwo[0] > rl[2] - rl[0], "two columns are wider than one");
        assertEquals(rl[2], rlTwo[2], 2, "rl grows to the left");
        assertEquals(lr[0], lrTwo[0], 2, "lr grows to the right");
        // position places the columns along the height, line across the width
        var top = place("vertical:rl position:0% align:start", "Hamburg");
        var bottom = place("vertical:rl position:100% align:end", "Hamburg");
        assertTrue(top[1] < bottom[1], "position moves the column down");
        var middle = place("vertical:rl line:50%,center", "Hamburg");
        assertTrue(Math.abs(centerX(middle) - WIDTH / 2) <= 3, "line centers the column across the width");
    }

    @Test
    @DisplayName("draws tabs and carriage returns as spaces, other controls as nothing, and other spaces as spaces")
    void characters() throws Exception {
        var plain = place("", "Ham burg");
        var tab = place("", "Ham\tburg");
        var control = place("", "Ham\u0007 burg");
        assertEquals(plain[2] - plain[0], control[2] - control[0], "a control character draws nothing");
        assertTrue(tab[2] - tab[0] > 0);
        for (var space : new String[]{"\u00A0", "\u3000", "\u1680", "\u2003", "\r"}) {
            var other = place("", "Ham" + space + "burg");
            assertTrue(other[2] - other[0] > 0, Integer.toHexString(space.charAt(0)));
        }
    }
}

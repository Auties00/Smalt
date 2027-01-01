package com.github.auties00.smalt.harness.players;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tries what is said of the parts of a low-latency playlist on lists that are right and on planted ones. */
@DisplayName("Low latency: the parts that a playlist lists")
class PartListTest {
    private static byte[] box(String type, int... values) {
        var box = ByteBuffer.allocate(8 + 4 * values.length).putInt(8 + 4 * values.length).put(type.getBytes(StandardCharsets.ISO_8859_1));
        for (var value : values) {
            box.putInt(value);
        }
        return box.array();
    }

    private static byte[] joined(byte[]... parts) {
        var all = new java.io.ByteArrayOutputStream();
        for (var part : parts) {
            all.writeBytes(part);
        }
        return all.toByteArray();
    }

    /** Returns a fragment of so many samples of 20 ms on a clock of 1000, from a time on. */
    private static byte[] part(int from, int samples) {
        var inside = joined(box("mfhd", 0, 1), box("tfhd", 0x020000, 1), box("tfdt", 0, from), box("trun", 0, samples));
        return joined(ByteBuffer.allocate(8).putInt(8 + inside.length).put("moof".getBytes(StandardCharsets.ISO_8859_1)).array(), inside);
    }

    /** Returns the faults of two segments of two parts of half a second, the line of each part changed by its number. */
    private static List<String> faults(boolean primed, BiFunction<Integer, String, String> change) {
        var published = Published.of();
        // a clock of 1000, samples of 20, and an edit that leaves out the first sample of a sound
        published.put("init.mp4", joined(box("mdhd", 0, 0, 0, 1000, 0), box("trex", 0, 1, 1, 20, 0, 0), box("elst", 0, 1, 0, primed ? 20 : 0,
                0x10000)));
        var text = new StringBuilder("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n");
        for (var number = 0; number < 4; number++) {
            var samples = primed && number == 0 ? 26 : 25;
            published.put("part" + number + ".m4s", part(number == 0 ? 0 : number * 500 + (primed ? 20 : 0), samples));
            text.append(change.apply(number, "#EXT-X-PART:DURATION=0.500000,URI=\"part" + number + ".m4s\"\n"));
            if (number % 2 == 1) {
                text.append("#EXTINF:1.0,\nsegment").append(number / 2).append(".m4s\n");
            }
        }
        return new ArrayList<>(PartList.faults(List.of(text.toString()), published, 2));
    }

    private static void fails(String says, BiFunction<Integer, String, String> change) {
        var faults = faults(false, change);
        assertTrue(faults.stream().anyMatch(fault -> fault.contains(says)), () -> says + " is not in " + faults);
    }

    @Test
    @DisplayName("parts that are right have no fault, also where the edit leaves out a sample of the first")
    void right() {
        assertEquals(List.of(), faults(false, (_, line) -> line));
        assertEquals(List.of(), faults(true, (_, line) -> line));
    }

    @Test
    @DisplayName("a part that was never published, one listed twice, one left out, and durations that are not the samples'")
    void wrong() {
        fails("never published", (number, line) -> number == 2 ? line.replace("part2", "part9") : line);
        fails("listed twice", (number, line) -> number == 2 ? line + line : line);
        fails("the parts last 1.5 s", (number, line) -> number == 2 ? "" : line);
        // the sum of the two is right
        fails("a part of 0.2 s holds 0.5 s", (number, line) -> number == 2 ? line.replace("0.500000", "0.200000")
                : number == 3 ? line.replace("0.500000", "0.800000") : line);
    }
}

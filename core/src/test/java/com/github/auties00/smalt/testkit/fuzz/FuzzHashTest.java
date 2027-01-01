package com.github.auties00.smalt.testkit.fuzz;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@DisplayName("What chooses the steps of an input")
class FuzzHashTest {
    @Test
    @DisplayName("the random serial numbers of Ogg streams and the sums over them do not, every other byte does")
    void serials() {
        var file = file("OggS");
        var other = file.clone();
        for (var page : new int[]{0, 60}) {
            for (var at : new int[]{14, 15, 16, 17, 22, 23, 24, 25}) {
                other[page + at] = (byte) (at * 7 + page);
            }
        }
        assertEquals(FuzzRun.hash(file), FuzzRun.hash(other));
        for (var at : new int[]{5, 13, 18, 21, 26, 40, 65, 119}) {
            var changed = file.clone();
            changed[at]++;
            assertNotEquals(FuzzRun.hash(file), FuzzRun.hash(changed), "byte " + at);
        }
        var wave = file("RIFF");
        var changed = wave.clone();
        changed[14]++;
        assertNotEquals(FuzzRun.hash(wave), FuzzRun.hash(changed));
    }

    @Test
    @DisplayName("a place the caller gives is that share of whatever file there is, and another for another place")
    void places() throws Exception {
        var places = new java.util.TreeSet<Long>();
        for (var place : new long[]{0, -1, 1L << 62, 1L << 63}) {
            Fuzz.all(() -> {
                var run = Fuzz.start("places");
                var at = run.place(file("OggS"), 1_000_000);
                assertEquals(at, run.place(file("RIFF"), 1_000_000));
                assertEquals(at, run.place(file("RIFF"), 1_001_000), 1_000);
                places.add(at);
                return run;
            }, new java.util.ArrayList<>(), place);
        }
        assertEquals(java.util.List.of(0L, 250_000L, 500_000L, 999_999L), java.util.List.copyOf(places));
        var run = Fuzz.start("bytes");
        assertNotEquals(run.place(file("OggS"), 1_000_000), run.place(file("RIFF"), 1_000_000));
    }

    private static byte[] file(String magic) {
        var file = new byte[120];
        for (var at = 0; at < 4; at++) {
            file[at] = file[60 + at] = (byte) magic.charAt(at);
        }
        return file;
    }
}

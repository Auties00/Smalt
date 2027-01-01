package com.github.auties00.smalt.capture.harness;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tries the count of pictures that never reached a reader. */
class FastWriterTest {
    @Test
    @DisplayName("a picture that is missing counts, one that came again does not")
    void gaps() {
        assertEquals(List.of(), FastWriter.gaps(List.of(197, 198, 199, 0, 1)));
        assertEquals(List.of(2), FastWriter.gaps(List.of(198, 1, 2)));
        assertEquals(List.of(60), FastWriter.gaps(List.of(5, 66)));
        // the same once more, and back by two
        assertEquals(List.of(-1, -3, -2), FastWriter.gaps(List.of(5, 5, 6, 4, 5, 7)));
        assertEquals(List.of(-2), FastWriter.gaps(List.of(0, 199, 1)));
        assertEquals(List.of(-2, 3), FastWriter.gaps(List.of(0, 199, 4)));
    }
}

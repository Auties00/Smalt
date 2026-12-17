package com.github.auties00.smalt.internal.io;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Compares a backlog, saved and restored at random, with a queue that is copied whole.
 */
@DisplayName("a backlog")
class BacklogTest {
    private static List<Integer> elements(Backlog<Integer> backlog) {
        var elements = new ArrayList<Integer>();
        backlog.forEach(elements::add);
        return elements;
    }

    @Test
    @DisplayName("behaves as a queue whose copies are independent")
    void copies() {
        var random = new Random(11);
        var live = new Backlog<Integer>();
        var kept = new Backlog<Integer>();
        var expected = new ArrayDeque<Integer>();
        var expectedKept = new ArrayDeque<Integer>();
        for (var step = 0; step < 100_000; step++) {
            switch (random.nextInt(12)) {
                case 0 -> {
                    kept.copyFrom(live);
                    expectedKept = new ArrayDeque<>(expected);
                }
                case 1 -> {
                    live.copyFrom(kept);
                    expected = new ArrayDeque<>(expectedKept);
                }
                case 2 -> {
                    if (random.nextInt(8) == 0) {
                        live.clear();
                        expected.clear();
                    }
                }
                case 3, 4, 5, 6, 7 -> {
                    live.add(step);
                    expected.add(step);
                }
                default -> {
                    assertEquals(expected.peek(), live.peek());
                    assertEquals(expected.poll(), live.poll());
                }
            }
            assertEquals(expected.size(), live.size());
            assertEquals(expected.isEmpty(), live.isEmpty());
            assertEquals(new ArrayList<>(expected), elements(live));
            assertEquals(new ArrayList<>(expectedKept), elements(kept));
        }
    }

    @Test
    @DisplayName("holds no null and gives null when it is empty")
    void empty() {
        var backlog = new Backlog<String>();
        assertThrows(NullPointerException.class, () -> backlog.add(null));
        assertNull(backlog.peek());
        assertNull(backlog.poll());
        assertTrue(backlog.isEmpty());
        assertThrows(NoSuchElementException.class, () -> backlog.iterator().next());
        backlog.addAll(List.of("a", "b"));
        assertEquals(2, backlog.size());
    }
}

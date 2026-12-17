package com.github.auties00.smalt.internal.codec;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Saves the elements of lists and queues of growing and shrinking sizes and puts them back after changes.
 */
@DisplayName("saved elements")
class SavedElementsTest {
    @Test
    @DisplayName("puts back what a queue held, in its order")
    void queue() {
        var saved = new SavedElements<Integer>();
        for (var size : new int[]{0, 3, 40, 5, 0}) {
            var queue = new ArrayDeque<Integer>();
            for (var i = 0; i < size; i++) {
                queue.add(i);
            }
            var expected = List.copyOf(queue);
            saved.save(queue);
            assertEquals(size, saved.size());
            queue.poll();
            queue.addFirst(-1);
            queue.add(-2);
            saved.restore(queue);
            assertEquals(expected, List.copyOf(queue));
        }
    }

    @Test
    @DisplayName("puts back what a list held, until it lets go")
    void list() {
        var saved = new SavedElements<String>();
        var list = new ArrayList<>(List.of("a", "b"));
        saved.save(list);
        list.clear();
        saved.restore(list);
        assertEquals(List.of("a", "b"), list);
        assertEquals("b", saved.get(1));
        saved.clear();
        saved.restore(list);
        assertEquals(List.of(), list);
    }
}

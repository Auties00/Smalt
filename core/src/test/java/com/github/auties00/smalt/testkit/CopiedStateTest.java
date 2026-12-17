package com.github.auties00.smalt.testkit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks states whose copy is complete, and states whose copy misses a value, an array, a nested object or a reference.
 */
@DisplayName("copied state")
class CopiedStateTest {
    private static final class Inner {
        private boolean flag;
    }

    private static final class State {
        private final double constant = Math.random();

        private final int[] owned = new int[3];

        private final Inner inner = new Inner();

        private long value;

        private Object shared;

        private void copyFrom(State other, String missed) {
            if (!missed.equals("value")) {
                value = other.value;
            }
            if (!missed.equals("owned")) {
                System.arraycopy(other.owned, 0, owned, 0, owned.length);
            }
            if (!missed.equals("inner.flag")) {
                inner.flag = other.inner.flag;
            }
            if (!missed.equals("shared")) {
                shared = other.shared;
            }
        }
    }

    private static void check(String missed, Set<String> skipped) throws Exception {
        CopiedState.assertCopiesEveryField(new State(), new State(), (to, from) -> to.copyFrom(from, missed), skipped,
                Map.of("shared", "value"));
    }

    @Test
    @DisplayName("accepts a complete copy, and one that misses a field named as scratch")
    void complete() throws Exception {
        check("", Set.of());
        check("owned", Set.of("owned"));
    }

    @Test
    @DisplayName("names the field a copy misses")
    void incomplete() {
        for (var missed : new String[]{"value", "owned", "inner.flag", "shared"}) {
            var failure = assertThrows(AssertionFailedError.class, () -> check(missed, Set.of()));
            assertTrue(failure.getMessage().contains("[" + missed + "]"), failure.getMessage());
        }
    }
}

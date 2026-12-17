package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.StreamSourceOptions;
import com.github.auties00.smalt.testkit.io.SimulatedStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Takes back calls of readers, alone and driven by others.
 */
@DisplayName("the calls of a reader")
class ReaderCallsTest {
    private static final class State implements ReaderState<State> {
        private int place;

        private final Backlog<String> queue = new Backlog<>();

        @Override
        public void copyFrom(State from) {
            place = from.place;
            queue.copyFrom(from.queue);
        }
    }

    private final ReaderCalls<State> outer = new ReaderCalls<>(State::new);

    private final ReaderCalls<State> inner = new ReaderCalls<>(State::new);

    @AfterEach
    void clearStatus() {
        Thread.interrupted();
    }

    private static List<String> queued(ReaderCalls<State> calls) {
        var elements = new ArrayList<String>();
        calls.state().queue.forEach(elements::add);
        return elements;
    }

    @Test
    @DisplayName("have no effect when they are interrupted, and keep theirs when they fail otherwise")
    void call() throws IOException, InterruptedException {
        outer.state().queue.add("a");
        outer.state().queue.add("b");
        assertThrows(InterruptedException.class, () -> outer.run(() -> {
            outer.state().place = 5;
            outer.state().queue.poll();
            outer.state().queue.add("c");
            throw new InterruptedException();
        }));
        assertEquals(0, outer.state().place);
        assertEquals(List.of("a", "b"), queued(outer));
        assertThrows(IOException.class, () -> outer.run(() -> {
            outer.state().place = 6;
            outer.state().queue.poll();
            throw new IOException();
        }));
        assertEquals(6, outer.state().place);
        assertEquals(List.of("b"), queued(outer));
        assertEquals(7, outer.<Integer, RuntimeException>call(() -> ++outer.state().place));
    }

    @Test
    @DisplayName("check the interrupt status first")
    void status() {
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> outer.run(() -> outer.state().place++));
        assertFalse(Thread.currentThread().isInterrupted());
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class, () -> outer.seek(() -> outer.state().place++));
        assertEquals(0, outer.state().place);
    }

    @Test
    @DisplayName("go back to their last progress")
    void progress() {
        assertThrows(InterruptedException.class, () -> outer.run(() -> {
            outer.state().place = 1;
            outer.progress();
            outer.state().place = 2;
            throw new InterruptedException();
        }));
        assertEquals(1, outer.state().place);
    }

    @Test
    @DisplayName("that seek take every reader they called with them")
    void seek() throws IOException, InterruptedException {
        for (var failure : List.of(new InterruptedException(), new IOException(), new IllegalStateException())) {
            assertThrows(failure.getClass(), () -> outer.<Exception>seek(() -> {
                outer.state().place = 1;
                inner.seek(() -> inner.state().place = 10);
                inner.run(() -> inner.state().place++);
                inner.progress();
                inner.move(() -> inner.state().queue.add("x"));
                throw failure;
            }));
            assertEquals(0, outer.state().place);
            assertEquals(0, inner.state().place);
            assertTrue(inner.state().queue.isEmpty());
        }
        outer.seek(() -> {
            assertThrows(IOException.class, () -> inner.seek(() -> {
                inner.state().place = 3;
                throw new IOException();
            }));
            assertEquals(0, inner.state().place);
            inner.seek(() -> inner.state().place = 4);
        });
        assertEquals(4, inner.state().place);
        inner.run(() -> inner.state().place++);
        assertEquals(5, inner.state().place);
    }

    @Test
    @DisplayName("release bytes only once they cannot be taken back")
    void release() throws IOException, InterruptedException {
        var options = StreamSourceOptions.builder().memoryBudget(16 << 10).build();
        try (var source = MediaSource.of(SimulatedStream.of(new byte[100_000]), -1, options)) {
            source.readFully(0, new byte[50_000], 0, 50_000);
            assertThrows(InterruptedException.class, () -> outer.run(() -> {
                outer.release(source, 40_000);
                throw new InterruptedException();
            }));
            assertTrue(ForwardOnlySource.keeps(source, 0, 50_000));
            assertThrows(InterruptedException.class, () -> outer.seek(() -> {
                inner.run(() -> inner.release(source, 40_000));
                throw new InterruptedException();
            }));
            assertTrue(ForwardOnlySource.keeps(source, 0, 50_000));
            outer.seek(() -> inner.run(() -> inner.release(source, 20_000)));
            assertFalse(ForwardOnlySource.keeps(source, 0, 1));
            assertTrue(ForwardOnlySource.keeps(source, 20_480, 50_000));
            outer.run(() -> {
                outer.release(source, 40_000);
                assertTrue(ForwardOnlySource.keeps(source, 20_480, 50_000));
                outer.progress();
                assertFalse(ForwardOnlySource.keeps(source, 20_480, 20_481));
            });
        }
    }
}

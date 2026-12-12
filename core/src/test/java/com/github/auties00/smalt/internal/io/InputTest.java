package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.exception.MediaException;
import com.github.auties00.smalt.io.MediaSource;
import com.github.auties00.smalt.io.MemoryMediaSource;
import com.github.auties00.smalt.testkit.container.CountingSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Covers the public in-memory source type and the inputs parsers read: an input of memory fails no read, and its
 * exact read past the end is {@link MediaException.Malformed}; an input of a source fails as the source does.
 */
@DisplayName("in-memory sources and parser inputs")
class InputTest {
    private static final byte[] DATA = {1, 2, 3, 4, 5, 6, 7, 8};

    @Nested
    @DisplayName("MemoryMediaSource")
    class Memory {
        @Test
        @DisplayName("is what every in-memory factory returns, and reads without declaring a failure")
        void factories() throws EOFException {
            try (var arena = Arena.ofShared()) {
                var segment = arena.allocate(DATA.length);
                segment.copyFrom(java.lang.foreign.MemorySegment.ofArray(DATA));
                var direct = ByteBuffer.allocateDirect(DATA.length).put(DATA).flip();
                for (MemoryMediaSource source : new MemoryMediaSource[]{MediaSource.of(DATA),
                        MediaSource.of(new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, 1, 8), MediaSource.of(ByteBuffer.wrap(DATA)),
                        MediaSource.of(direct), MediaSource.of(segment)}) {
                    var buffer = new byte[8];
                    assertEquals(8, source.read(0, buffer, 0, 8));
                    assertArrayEquals(DATA, buffer);
                    assertEquals(-1, source.read(8, buffer, 0, 1));
                    assertEquals(0, source.read(8, buffer, 0, 0));
                    source.readFully(4, buffer, 0, 4);
                    assertArrayEquals(new byte[]{5, 6, 7, 8}, Arrays.copyOf(buffer, 4));
                    assertThrows(EOFException.class, () -> source.readFully(6, buffer, 0, 4));
                    assertThrows(EOFException.class, () -> source.readFully(9, buffer, 0, 1));
                    assertThrows(IndexOutOfBoundsException.class, () -> source.readFully(-1, buffer, 0, 1));
                    source.close();
                }
            }
        }
    }

    @Nested
    @DisplayName("Input")
    class Inputs {
        @Test
        @DisplayName("of memory: reads fail nothing, an exact read past the end is Malformed at the end offset")
        void memory() {
            var input = Input.of(MediaSource.of(DATA));
            assertInstanceOf(Input.Memory.class, input);
            var buffer = new byte[8];
            assertEquals(3, input.readAvailable(5, buffer, 0, 8));
            assertEquals(0, input.readAvailable(-1, buffer, 0, 8));
            assertEquals(0, input.readAvailable(20, buffer, 0, 8));
            assertEquals(2, input.read(6, buffer, 0, 4));
            var malformed = assertThrows(MediaException.Malformed.class, () -> input.readFully(6, buffer, 0, 4));
            assertEquals(8, malformed.position().orElseThrow());
            assertEquals(8, input.size());
        }

        @Test
        @DisplayName("of a source: an exact read past the end is EOFException, as the source reports it")
        void source() throws Exception {
            var source = new CountingSource(DATA);
            var input = Input.of(source);
            assertInstanceOf(Input.Source.class, input);
            var buffer = new byte[8];
            assertEquals(3, input.readAvailable(5, buffer, 0, 8));
            assertThrows(EOFException.class, () -> input.readFully(6, buffer, 0, 4));
            input.readFully(0, buffer, 0, 8);
            assertArrayEquals(DATA, buffer);
        }

        @Test
        @DisplayName("slice: a range reads as its own input, of memory over an array, a buffer or a segment")
        void sliceMemory() {
            try (var arena = Arena.ofShared()) {
                var segment = arena.allocate(DATA.length);
                segment.copyFrom(java.lang.foreign.MemorySegment.ofArray(DATA));
                for (var source : new MemoryMediaSource[]{MediaSource.of(DATA),
                        MediaSource.of(new byte[]{9, 1, 2, 3, 4, 5, 6, 7, 8, 9}, 1, 8),
                        MediaSource.of(ByteBuffer.allocateDirect(8).put(DATA).flip()), MediaSource.of(segment)}) {
                    var input = Input.of(source).slice(2, 4);
                    assertInstanceOf(Input.Memory.class, input);
                    assertEquals(4, input.size());
                    var buffer = new byte[8];
                    assertEquals(4, input.readAvailable(0, buffer, 0, 8));
                    assertArrayEquals(new byte[]{3, 4, 5, 6}, Arrays.copyOf(buffer, 4));
                    assertThrows(MediaException.Malformed.class, () -> input.readFully(2, buffer, 0, 3));
                    assertEquals(6, Input.of(source).slice(2, -1).size());
                    assertThrows(IllegalArgumentException.class, () -> Input.of(source).slice(5, 4));
                }
            }
        }

        @Test
        @DisplayName("slice of a source reads the range of the source")
        void sliceSource() throws Exception {
            var input = Input.of(new CountingSource(DATA)).slice(3, 3);
            assertInstanceOf(Input.Source.class, input);
            var buffer = new byte[8];
            assertEquals(3, input.readAvailable(0, buffer, 0, 8));
            assertArrayEquals(new byte[]{4, 5, 6}, Arrays.copyOf(buffer, 3));
        }

        @Test
        @DisplayName("readAll copies an input within the byte limit")
        void readAll() throws Exception {
            var limits = com.github.auties00.smalt.MediaLimits.builder().maxBytes(DATA.length).build();
            var memory = Input.of(MediaSource.of(DATA));
            var copy = memory.readAll(limits, true);
            assertArrayEquals(DATA, copy);
            copy[0] = 42;
            assertEquals(1, DATA[0]);
            assertArrayEquals(DATA, Input.of(new CountingSource(DATA)).readAll(limits, false));
            var small = com.github.auties00.smalt.MediaLimits.builder().maxBytes(DATA.length - 1).build();
            assertThrows(MediaException.LimitExceeded.class, () -> memory.readAll(small, true));
            assertThrows(MediaException.LimitExceeded.class,
                    () -> Input.of(new CountingSource(DATA)).readAll(small, true));
        }
    }
}

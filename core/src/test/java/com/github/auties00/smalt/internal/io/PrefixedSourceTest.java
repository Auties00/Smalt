package com.github.auties00.smalt.internal.io;

import com.github.auties00.smalt.io.MediaSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PrefixedSource")
class PrefixedSourceTest {
    private static final byte[] PREFIX = {100, 101, 102};
    private static final byte[] PARENT = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};

    /** The bytes the source presents: the prefix, then bytes 2 to 7 of the parent. */
    private static byte[] expected() {
        var bytes = Arrays.copyOf(PREFIX, PREFIX.length + 6);
        System.arraycopy(PARENT, 2, bytes, PREFIX.length, 6);
        return bytes;
    }

    private static PrefixedSource source() {
        return new PrefixedSource(PREFIX, MediaSource.of(PARENT), 2, 6);
    }

    @Test
    @DisplayName("presents the prefix and then the slice, to read and to readOnce, from every position")
    void reads() throws Exception {
        var expected = expected();
        var source = source();
        assertEquals(expected.length, source.size());
        for (var position = 0; position < expected.length; position++) {
            for (var once : new boolean[]{false, true}) {
                var buffer = new byte[expected.length + 2];
                var total = 0;
                while (position + total < expected.length) {
                    var count = once ? source.readOnce(position + total, buffer, 1 + total, expected.length - position - total)
                            : source.read(position + total, buffer, 1 + total, expected.length - position - total);
                    assertTrue(count > 0, "progress at " + (position + total));
                    total += count;
                }
                assertArrayEquals(Arrays.copyOfRange(expected, position, expected.length),
                        Arrays.copyOfRange(buffer, 1, 1 + total), "from " + position + (once ? ", once" : ""));
            }
        }
        assertTrue(source.read(expected.length, new byte[4], 0, 4) <= 0, "nothing past the end");
    }

    @Test
    @DisplayName("readOnce across the end of the prefix returns the prefix and the slice in one call")
    void readOnceAcrossPrefix() throws Exception {
        var buffer = new byte[5];
        assertEquals(5, source().readOnce(1, buffer, 0, 5));
        assertArrayEquals(new byte[]{101, 102, 2, 3, 4}, buffer);
    }

    @Test
    @DisplayName("keeps the prefix it is given, and is local, kept and in memory as its parent is")
    void prefixAndParent() throws Exception {
        var prefix = PREFIX.clone();
        var source = new PrefixedSource(prefix, MediaSource.of(PARENT), 2, 6);
        prefix[0] = 0;
        var buffer = new byte[1];
        source.read(0, buffer, 0, 1);
        assertEquals(100, buffer[0]);
        assertTrue(source.isLocal());
        assertTrue(source.isLocal(0, 2));
        assertTrue(source.isLocal(1, 9));
        assertTrue(source.keeps(0, 2));
        assertTrue(source.keeps(1, 9));
        assertTrue(source.fitsInMemory(2));
        assertTrue(source.fitsInMemory(9));
        source.release(1);
        source.release(5);
        source.read(0, buffer, 0, 1);
        assertEquals(100, buffer[0], "a release never drops the prefix");
    }

    @Test
    @DisplayName("rejects a negative position and a buffer range out of bounds")
    void bounds() {
        var source = source();
        assertThrows(IndexOutOfBoundsException.class, () -> source.read(-1, new byte[1], 0, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> source.read(0, new byte[1], 1, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> source.readOnce(0, new byte[1], 0, 2));
    }
}

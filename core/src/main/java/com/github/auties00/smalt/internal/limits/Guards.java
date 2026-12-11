package com.github.auties00.smalt.internal.limits;

import com.github.auties00.smalt.exception.MediaException;

/**
 * Checks the positions, lengths and counts that untrusted input declares, before a parser or decoder uses them.
 *
 * <p>Explicit validation is the only source of {@link MediaException.Malformed}: nothing in the module catches a
 * runtime exception or an {@link Error} to report it as a media failure. A parser checks every value it reads before
 * it indexes an array, sizes an allocation or recurses with it: a position or length with the methods of this class,
 * an allocation that the input sizes with {@link LimitChecks}, a nesting depth with an explicit counter checked by
 * {@link LimitChecks#checkDepth}. A deliberate implicit bounds check, where one is cheaper than the explicit one on
 * a hot path, is a narrow local {@code catch} of the exact JDK exception at the statement that raises it. An
 * exception the virtual machine raises anywhere else escapes the entry point unchecked: it is a defect of the module,
 * not a property of the input.
 *
 * <p>Messages name the input with the {@code what} argument, a noun phrase such as {@code "JPEG segment"}.
 * This class is thread-safe.
 */
public final class Guards {
    /**
     * Prevents instantiation.
     */
    private Guards() {
        throw new AssertionError();
    }

    /**
     * Checks that a range declared by the input lies within the bytes available.
     *
     * @param offset the first byte of the range, as the input declares it
     * @param length the length of the range, as the input declares it
     * @param size the number of bytes available
     * @param what the structure that declares the range, a noun phrase for messages
     * @return {@code offset}
     * @throws MediaException.Malformed if {@code offset} or {@code length} is negative or the range ends past
     * {@code size}
     */
    public static int checkRange(long offset, long length, long size, String what) throws MediaException.Malformed {
        if (offset < 0 || length < 0 || offset > size || length > size - offset) {
            throw new MediaException.Malformed(what + " at " + offset + " of " + length + " bytes exceeds the "
                    + size + " bytes available");
        }
        return (int) offset;
    }

    /**
     * Checks that an index declared by the input selects an entry of a table.
     *
     * @param index the index, as the input declares it
     * @param size the number of entries
     * @param what the table, a noun phrase for messages
     * @return {@code index}
     * @throws MediaException.Malformed if {@code index} is negative or at least {@code size}
     */
    public static int checkIndex(long index, long size, String what) throws MediaException.Malformed {
        if (index < 0 || index >= size) {
            throw new MediaException.Malformed(what + " index " + index + " is outside the " + size + " entries");
        }
        return (int) index;
    }
}

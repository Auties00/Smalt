package com.github.auties00.smalt.internal.io;

import java.util.Collection;

/**
 * What changes in a reader while it reads: its place in the source, time stamps, flags, the packets it holds back.
 *
 * <p>A reader keeps all of it in one object of this type, so that {@link ReaderCalls} can save it before a call and put
 * it back when an interrupt ends the call. A field of the reader itself is final, or a cache whose content no caller
 * can tell from an empty one.
 *
 * @param <S> the type of the state itself
 */
public interface ReaderState<S extends ReaderState<S>> {
    /**
     * Makes this state equal to another one.
     *
     * <p>Arrays and collections that belong to the state are copied into those this state holds; objects that never
     * change once they are reachable, such as packets, are shared. A table that only grows is shared too, and the state
     * holds its length. The method allocates nothing once this state has held as much as {@code from}.
     *
     * @param from the state to copy, which stays as it is
     */
    void copyFrom(S from);

    /**
     * Follows {@link #copyFrom} when the state of the reader, rather than a saved one, was put back: cuts tables that
     * only grow back to the length the state holds.
     */
    default void restored() {
    }

    /**
     * Makes a collection that belongs to a state hold the elements of another one, in their order.
     *
     * @param <T> the type of the elements
     * @param from the elements
     * @param to the collection to fill, whose own elements go
     */
    static <T> void copy(Collection<T> from, Collection<T> to) {
        // most calls find both empty: neither clear() nor addAll() is free then
        if (!to.isEmpty()) {
            to.clear();
        }
        if (!from.isEmpty()) {
            to.addAll(from);
        }
    }

    /**
     * The state of a reader that has none beyond the position of its {@link SourceReader}.
     */
    final class None implements ReaderState<None> {
        /**
         * Constructs the empty state.
         */
        public None() {
        }

        @Override
        public void copyFrom(None from) {
        }
    }
}

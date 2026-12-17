package com.github.auties00.smalt.internal.codec;

import java.util.Arrays;
import java.util.Collection;
import java.util.function.Consumer;

/**
 * The elements a list or a queue held before a call, to put back when the call is given up.
 *
 * <p>An encoder saves its queues before every picture, so neither method allocates once the array holds as many
 * elements as the queue has, which {@code addAll} between collections does on every call. Instances are not
 * thread-safe.
 *
 * @param <T> the type of the elements
 */
public final class SavedElements<T> {
    private final Consumer<T> keep = this::add;

    private Object[] elements = new Object[8];

    private int size;

    /**
     * Keeps the elements of a collection in its order, in place of those kept before.
     *
     * @param from the collection, a list or a queue
     */
    public void save(Collection<T> from) {
        var previous = size;
        size = 0;
        from.forEach(keep);
        for (var i = size; i < previous; i++) {
            elements[i] = null;
        }
    }

    /**
     * Makes a collection hold the kept elements, in their order, and nothing else.
     *
     * @param to the collection, a list or a queue
     */
    public void restore(Collection<T> to) {
        to.clear();
        for (var i = 0; i < size; i++) {
            to.add(get(i));
        }
    }

    /**
     * {@return the number of elements kept}
     */
    public int size() {
        return size;
    }

    /**
     * Returns a kept element.
     *
     * @param index the index of the element, from 0 to less than {@link #size()}
     * @return the element
     */
    @SuppressWarnings("unchecked")
    public T get(int index) {
        return (T) elements[index];
    }

    /**
     * Lets go of the kept elements.
     */
    public void clear() {
        Arrays.fill(elements, 0, size, null);
        size = 0;
    }

    private void add(T element) {
        if (size == elements.length) {
            elements = Arrays.copyOf(elements, 2 * size);
        }
        elements[size++] = element;
    }
}

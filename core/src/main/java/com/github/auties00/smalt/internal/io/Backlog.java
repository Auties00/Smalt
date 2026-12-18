package com.github.auties00.smalt.internal.io;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * A queue that belongs to a {@link ReaderState}: the packets or frames a reader holds back.
 *
 * <p>{@link #copyFrom} takes the same time whatever the number of elements, so a reader can save a queue of thousands
 * of packets before every call. It shares the elements with the other queue, as a list whose links only the queue in
 * use changes. Of the copies of one queue only the one that was changed last, or one just restored from a copy, may
 * be changed; a copy is otherwise only copied back. Instances are not thread-safe.
 *
 * @param <T> the type of the elements
 */
public final class Backlog<T> implements ReaderState<Backlog<T>>, Iterable<T> {
    private static final class Node<T> {
        private final T value;

        private Node<T> next;

        private Node(T value) {
            this.value = value;
        }
    }

    private Node<T> head;

    private Node<T> tail;

    private int size;

    /**
     * Constructs an empty queue.
     */
    public Backlog() {
    }

    /**
     * Adds an element at the end.
     *
     * @param element the element to add
     */
    public void add(T element) {
        var node = new Node<>(Objects.requireNonNull(element, "element"));
        if (size == 0) {
            head = node;
        } else {
            tail.next = node;
        }
        tail = node;
        size++;
    }

    /**
     * Adds elements at the end, in their order.
     *
     * @param elements the elements to add
     */
    public void addAll(Iterable<? extends T> elements) {
        for (var element : elements) {
            add(element);
        }
    }

    /**
     * Returns the first element, which stays in the queue.
     *
     * @return the element, or {@code null} when the queue is empty
     */
    public T peek() {
        return size == 0 ? null : head.value;
    }

    /**
     * Takes the first element out of the queue.
     *
     * @return the element, or {@code null} when the queue is empty
     */
    public T poll() {
        if (size == 0) {
            return null;
        }
        var value = head.value;
        if (--size == 0) {
            clear();
        } else {
            head = head.next;
        }
        return value;
    }

    /**
     * {@return whether the queue holds no element}
     */
    public boolean isEmpty() {
        return size == 0;
    }

    /**
     * {@return the number of elements}
     */
    public int size() {
        return size;
    }

    /**
     * Takes every element out of the queue.
     */
    public void clear() {
        head = null;
        tail = null;
        size = 0;
    }

    @Override
    public void copyFrom(Backlog<T> from) {
        head = from.head;
        tail = from.tail;
        size = from.size;
    }

    /**
     * Returns an iterator over the elements, from the first to the last, which cannot remove them.
     *
     * @return the iterator
     */
    @Override
    public Iterator<T> iterator() {
        return new Iterator<>() {
            // the links past the size belong to another copy
            private int left = size;

            private Node<T> node = head;

            @Override
            public boolean hasNext() {
                return left > 0;
            }

            @Override
            public T next() {
                if (left == 0) {
                    throw new NoSuchElementException();
                }
                left--;
                var value = node.value;
                node = node.next;
                return value;
            }
        };
    }
}

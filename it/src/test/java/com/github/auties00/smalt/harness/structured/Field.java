package com.github.auties00.smalt.harness.structured;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/**
 * One choice of a description. The first value is the plainest one: a description that names no other has it, and
 * shrinking goes towards it.
 *
 * @param name the name, as a description spells it
 * @param values the values, at most 256, as a description spells them
 */
record Field(String name, List<String> values) {
    Field {
        if (values.isEmpty() || values.size() > 256 || values.stream().distinct().count() != values.size()) {
            throw new IllegalArgumentException(name + " needs up to 256 different values: " + values);
        }
        values = List.copyOf(values);
    }

    static Field of(String name, Object... values) {
        return new Field(name, Arrays.stream(values).map(Object::toString).toList());
    }

    /** Returns a field of the numbers from 0 to one below a count. */
    static Field upTo(String name, int count) {
        return new Field(name, IntStream.range(0, count).mapToObj(Integer::toString).toList());
    }
}

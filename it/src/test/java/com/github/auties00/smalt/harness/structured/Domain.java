package com.github.auties00.smalt.harness.structured;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * A family of inputs: the choices that describe one, and what is done with it.
 *
 * <p>Every combination of values is an input: a value another one leaves no room for, such as the codec of a container
 * that does not hold it, is replaced by {@link #settle}, so that a description never says what was not done.
 *
 * @param name the name, also of the fuzz target
 * @param fields the choices, in the order of the bytes the fuzzer changes
 * @param settle replaces the values that do not fit the others
 * @param body builds the input, runs the operations and states the rules
 */
record Domain(String name, List<Field> fields, UnaryOperator<Description> settle, Body body) {
    /** Runs a description. */
    @FunctionalInterface
    interface Body {
        void run(Description description, Trial trial) throws Exception;
    }

    Domain {
        fields = List.copyOf(fields);
        if (fields.stream().map(Field::name).distinct().count() != fields.size()) {
            throw new IllegalArgumentException("two fields of " + name + " share a name");
        }
    }

    /** {@return every domain} */
    static List<Domain> all() {
        return List.of(MediaDomain.DOMAIN, WriterDomain.DOMAIN, PictureDomain.DOMAIN, DamageDomain.DOMAIN);
    }

    static Domain named(String name) {
        return all().stream().filter(domain -> domain.name().equals(name)).findFirst().orElseThrow(() ->
                new IllegalArgumentException("no domain " + name));
    }

    int index(String field) {
        for (var index = 0; index < fields.size(); index++) {
            if (fields.get(index).name().equals(field)) {
                return index;
            }
        }
        throw new IllegalArgumentException(name + " has no field " + field);
    }

    /** Repeats fields under numbered names, {@code <prefix><number>.<name>}. */
    static List<Field> repeated(String prefix, int count, List<Field> fields) {
        var all = new ArrayList<Field>();
        for (var number = 1; number <= count; number++) {
            for (var field : fields) {
                all.add(new Field(prefix + number + "." + field.name(), field.values()));
            }
        }
        return all;
    }
}

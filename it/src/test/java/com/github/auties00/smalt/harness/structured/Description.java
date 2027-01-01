package com.github.auties00.smalt.harness.structured;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * An input as a list of choices: one value for each {@link Field} of a {@link Domain}. The fuzzer changes its bytes, one
 * for each choice, so that any bytes are a description and a changed byte is one changed choice; people read its text,
 * one line for each choice that is not the plainest one. Instances are immutable.
 */
final class Description {
    /** The word the text of a description starts with, before the name of its domain. */
    private static final String HEAD = "structured";

    private final Domain domain;
    private final int[] choices;

    private Description(Domain domain, int[] choices) {
        this.domain = domain;
        this.choices = choices;
    }

    /** Reads the bytes of a fuzzer: any bytes will do, and those that are missing stand for the plainest values. */
    static Description decode(Domain domain, byte[] data) {
        var choices = new int[domain.fields().size()];
        for (var index = 0; index < Math.min(data.length, choices.length); index++) {
            choices[index] = (data[index] & 0xFF) % domain.fields().get(index).values().size();
        }
        return new Description(domain, choices).settled();
    }

    static Description random(Domain domain, Random random) {
        var data = new byte[domain.fields().size()];
        random.nextBytes(data);
        return decode(domain, data);
    }

    private Description settled() {
        return domain.settle().apply(this);
    }

    byte[] encode() {
        var data = new byte[choices.length];
        for (var index = 0; index < data.length; index++) {
            data[index] = (byte) choices[index];
        }
        return data;
    }

    /** Whether data is the text of a description, as a saved finding is. */
    static boolean isText(byte[] data) {
        return new String(data, 0, Math.min(data.length, HEAD.length() + 1), StandardCharsets.US_ASCII)
                .equals(HEAD + " ");
    }

    /**
     * Reads the text of a description; lines that start with {@code #} are comments.
     *
     * @throws IllegalArgumentException if a line names no field or no value of it, or a value does not fit the others:
     *         such a text would run something else than it says
     */
    static Description parse(String text) {
        var lines = text.lines().map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#")).toList();
        var head = lines.isEmpty() ? new String[0] : lines.getFirst().split(" ");
        if (head.length != 2 || !head[0].equals(HEAD)) {
            throw new IllegalArgumentException("a description starts with " + HEAD + " and its domain");
        }
        var domain = Domain.named(head[1]);
        var choices = new int[domain.fields().size()];
        for (var line : lines.subList(1, lines.size())) {
            var parts = line.split(" ", 2);
            var index = domain.index(parts[0]);
            choices[index] = parts.length < 2 ? -1 : domain.fields().get(index).values().indexOf(parts[1]);
            if (choices[index] < 0) {
                throw new IllegalArgumentException("no such value: " + line);
            }
        }
        var parsed = new Description(domain, choices);
        if (!Arrays.equals(parsed.settled().choices, choices)) {
            throw new IllegalArgumentException("values that do not fit each other, settled as\n" + parsed.settled());
        }
        return parsed;
    }

    Domain domain() {
        return domain;
    }

    String get(String field) {
        var index = domain.index(field);
        return domain.fields().get(index).values().get(choices[index]);
    }

    int number(String field) {
        return Integer.parseInt(get(field));
    }

    long big(String field) {
        return Long.parseLong(get(field));
    }

    /** {@return a field of 256 values as a place from 0 up to 1} */
    double place(String field) {
        return choices[domain.index(field)] / 256.0;
    }

    int choice(String field) {
        return choices[domain.index(field)];
    }

    /** Whether a field has its plainest value. */
    boolean plain(String field) {
        return choice(field) == 0;
    }

    /** Returns the description with another value, which may leave others without room: only {@code settle} calls it. */
    Description with(String field, int choice) {
        var changed = choices.clone();
        changed[domain.index(field)] = choice;
        return new Description(domain, changed);
    }

    Description with(String field, String value) {
        var choice = domain.fields().get(domain.index(field)).values().indexOf(value);
        if (choice < 0) {
            throw new IllegalArgumentException(field + " cannot be " + value);
        }
        return with(field, choice);
    }

    /** Sets every field whose name starts with a prefix to its plainest value. */
    Description without(String prefix) {
        var changed = choices.clone();
        for (var index = 0; index < changed.length; index++) {
            if (domain.fields().get(index).name().startsWith(prefix)) {
                changed[index] = 0;
            }
        }
        return new Description(domain, changed);
    }

    /** {@return the choices that are not the plainest ones} */
    int size() {
        return (int) Arrays.stream(choices).filter(choice -> choice != 0).count();
    }

    /**
     * Returns plainer descriptions to try, the plainest first: without a whole group of fields, with the plainest value
     * of one, and with a value half way to it.
     */
    List<Description> plainer() {
        var tried = new ArrayList<Description>();
        domain.fields().stream().map(Field::name).filter(name -> name.contains("."))
                .map(name -> name.substring(0, name.indexOf('.') + 1)).distinct().forEach(prefix ->
                        tried.add(without(prefix).settled()));
        for (var divisor : new int[]{0, 2, 1}) {
            for (var index = 0; index < choices.length; index++) {
                if (choices[index] != 0) {
                    var changed = choices.clone();
                    changed[index] = divisor == 0 ? 0 : divisor == 2 ? changed[index] / 2 : changed[index] - 1;
                    tried.add(new Description(domain, changed).settled());
                }
            }
        }
        // settling may bring back what was taken away
        tried.removeIf(other -> other.weight() >= weight());
        return tried.stream().distinct().toList();
    }

    /** What shrinking makes smaller: first the choices that are not the plainest, then how far they are from them. */
    private long weight() {
        return size() * 100_000L + Arrays.stream(choices).sum();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Description that && domain == that.domain && Arrays.equals(choices, that.choices);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(choices);
    }

    /** {@return the text, which {@link #parse} reads} */
    @Override
    public String toString() {
        var text = new StringBuilder(HEAD).append(' ').append(domain.name()).append('\n');
        for (var index = 0; index < choices.length; index++) {
            if (choices[index] != 0) {
                var field = domain.fields().get(index);
                text.append(field.name()).append(' ').append(field.values().get(choices[index])).append('\n');
            }
        }
        return text.toString();
    }
}

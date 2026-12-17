package com.github.auties00.smalt.testkit;

import com.github.auties00.smalt.internal.io.Backlog;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks the {@code copyFrom} method of a state object an encoder saves before every picture and restores when the
 * picture is given up: a field the method forgets would survive the restore.
 *
 * <p>Every field is set to a new value, the state is saved into a second instance, every field is changed again, and the
 * state is restored; then every field must have the value it had at the save. The fields follow a convention: the elements
 * of a {@code final} array and the fields of a {@code final} object belong to the state, so they are changed in place,
 * while another reference is shared between the copies, so it is replaced. A {@code final} {@link Backlog} gets one
 * more element. A {@code final} field that is neither is a
 * constant of the instance.
 */
public final class CopiedState {
    private final Random random = new Random(7);

    private final Set<String> skipped;

    private final Map<String, Object> references;

    private final Map<Object, Integer> identities = new IdentityHashMap<>();

    private CopiedState(Set<String> skipped, Map<String, Object> references) {
        this.skipped = skipped;
        this.references = references;
    }

    /**
     * Checks that a copy method copies every field of a state object.
     *
     * @param live the instance saved, changed and restored
     * @param kept the instance that holds the copy, made with the same arguments
     * @param copyFrom copies the state of its second argument into its first
     * @param skipped the names of the fields that are no part of the state: scratch memory and the arrays that only
     * the constructor writes
     * @param references a value for each field of an object type that is {@code null} in {@code live}, by name
     * @param <T> the type of the state
     */
    public static <T> void assertCopiesEveryField(T live, T kept, BiConsumer<T, T> copyFrom, Set<String> skipped,
                                                  Map<String, Object> references) throws IllegalAccessException {
        var check = new CopiedState(skipped, new HashMap<>(references));
        check.change(live);
        var saved = check.values(live);
        assertTrue(saved.keySet().stream().map(CopiedState::simpleName).toList().containsAll(references.keySet()),
                "a reference names no field");
        copyFrom.accept(kept, live);
        check.change(live);
        var changed = check.values(live);
        for (var entry : saved.entrySet()) {
            assertNotEquals(entry.getValue(), changed.get(entry.getKey()), () -> entry.getKey() + " did not change");
        }
        copyFrom.accept(live, kept);
        var restored = check.values(live);
        var lost = new ArrayList<String>();
        for (var entry : saved.entrySet()) {
            if (!entry.getValue().equals(restored.get(entry.getKey()))) {
                lost.add(entry.getKey());
            }
        }
        assertEquals(List.of(), lost, () -> "fields of " + live.getClass().getSimpleName() + " copyFrom does not copy");
    }

    /**
     * Checks a state object without scratch memory whose references are all set.
     *
     * @param live the instance saved, changed and restored
     * @param kept the instance that holds the copy, made with the same arguments
     * @param copyFrom copies the state of its second argument into its first
     * @param <T> the type of the state
     */
    public static <T> void assertCopiesEveryField(T live, T kept, BiConsumer<T, T> copyFrom)
            throws IllegalAccessException {
        assertCopiesEveryField(live, kept, copyFrom, Set.of(), Map.of());
    }

    private static String simpleName(String path) {
        return path.substring(path.lastIndexOf('.') + 1);
    }

    private List<Field> fields(Object state) {
        var fields = new ArrayList<Field>();
        for (Class<?> type = state.getClass(); type != Object.class; type = type.getSuperclass()) {
            for (var field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || skipped.contains(field.getName())) {
                    continue;
                }
                field.setAccessible(true);
                fields.add(field);
            }
        }
        return fields;
    }

    /**
     * Returns whether the elements of a field's value belong to the state.
     */
    private static boolean owned(Field field) {
        var type = field.getType();
        return Modifier.isFinal(field.getModifiers()) && !type.isPrimitive() && !type.isEnum() && !type.isRecord()
                && type != String.class;
    }

    private void change(Object state) throws IllegalAccessException {
        for (var field : fields(state)) {
            var type = field.getType();
            var value = field.get(state);
            if (owned(field)) {
                if (value != null) {
                    changeInPlace(value);
                }
            } else if (Modifier.isFinal(field.getModifiers())) {
                continue;
            } else if (type.isPrimitive()) {
                field.set(state, other(type, value));
            } else if (value == null) {
                var reference = references.get(field.getName());
                if (reference == null) {
                    reference = sample(type);
                }
                var found = reference;
                assertTrue(found != null, () -> field + " is null: the test must name a value for it");
                field.set(state, reference);
            } else {
                references.putIfAbsent(field.getName(), value);
                field.set(state, null);
            }
        }
    }

    /**
     * Returns some value of a type that a class without one in its fields can do with: the identity is all that counts.
     */
    private static Object sample(Class<?> type) {
        if (type.isArray()) {
            return Array.newInstance(type.componentType(), 1);
        }
        if (type.isAssignableFrom(ArrayList.class)) {
            return new ArrayList<>();
        }
        try {
            if (type.isRecord()) {
                var constructor = type.getDeclaredConstructors()[0];
                constructor.setAccessible(true);
                return constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                        .map(parameter -> Array.get(Array.newInstance(parameter, 1), 0)).toArray());
            }
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (ReflectiveOperationException exception) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void changeInPlace(Object value) throws IllegalAccessException {
        if (value instanceof Backlog<?> backlog) {
            ((Backlog<Object>) backlog).add(new Object());
            return;
        }
        if (!value.getClass().isArray()) {
            assertTrue(value.getClass().getName().startsWith("com.github.auties00.smalt."),
                    () -> "the test cannot change a " + value.getClass());
            change(value);
            return;
        }
        var element = value.getClass().componentType();
        for (var i = 0; i < Array.getLength(value); i++) {
            if (element.isPrimitive()) {
                Array.set(value, i, other(element, Array.get(value, i)));
            } else if (Array.get(value, i) != null) {
                changeInPlace(Array.get(value, i));
            }
        }
    }

    private Object other(Class<?> type, Object value) {
        if (type == boolean.class) {
            return !(boolean) value;
        }
        var step = 1 + random.nextInt(50);
        if (type == double.class) {
            return (double) value + step + 0.5;
        }
        if (type == float.class) {
            return (float) value + step + 0.5f;
        }
        if (type == long.class) {
            return (long) value + step;
        }
        if (type == int.class) {
            return (int) value + step;
        }
        if (type == short.class) {
            return (short) ((short) value + step);
        }
        if (type == char.class) {
            return (char) ((char) value + step);
        }
        return (byte) ((byte) value + step);
    }

    /**
     * Returns the value of every field by its path: a list of the elements of an array that belongs to the state, the
     * identity of a shared reference.
     */
    private Map<String, Object> values(Object state) throws IllegalAccessException {
        var values = new LinkedHashMap<String, Object>();
        collect("", state, values);
        return values;
    }

    private void collect(String path, Object state, Map<String, Object> values) throws IllegalAccessException {
        for (var field : fields(state)) {
            var name = path + field.getName();
            var value = field.get(state);
            if (owned(field)) {
                if (value != null) {
                    collectInPlace(name, value, values);
                }
            } else if (!Modifier.isFinal(field.getModifiers())) {
                var reference = value != null && !field.getType().isPrimitive();
                values.put(name, reference ? "reference " + identities.computeIfAbsent(value, _ -> identities.size())
                        : String.valueOf(value));
            }
        }
    }

    private void collectInPlace(String name, Object value, Map<String, Object> values) throws IllegalAccessException {
        if (value instanceof Backlog<?> backlog) {
            var elements = new ArrayList<>();
            for (var element : backlog) {
                elements.add(identities.computeIfAbsent(element, _ -> identities.size()));
            }
            values.put(name, elements);
            return;
        }
        if (!value.getClass().isArray()) {
            collect(name + ".", value, values);
            return;
        }
        var primitive = value.getClass().componentType().isPrimitive();
        var elements = new ArrayList<>();
        for (var i = 0; i < Array.getLength(value); i++) {
            if (primitive) {
                elements.add(Array.get(value, i));
            } else if (Array.get(value, i) != null) {
                collectInPlace(name + "[" + i + "]", Array.get(value, i), values);
            }
        }
        if (primitive && !elements.isEmpty()) {
            values.put(name, elements);
        }
    }
}

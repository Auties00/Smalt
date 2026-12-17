package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.internal.io.ReadAheadCache;
import com.github.auties00.smalt.internal.io.ReaderCalls;
import com.github.auties00.smalt.internal.io.ReaderState;
import com.github.auties00.smalt.internal.io.SourceReader;
import com.github.auties00.smalt.testkit.CopiedState;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks by reflection that nothing a reader changes can be forgotten when an interrupted call is taken back: a reader
 * keeps all of it in the {@link ReaderState} its {@link ReaderCalls} saves, and {@code copyFrom} copies every field.
 *
 * <p>A field of the reader itself may change when it is final and of a type that cannot, or when the test names it with
 * the reason why no caller can see its changes: a cache, scratch memory, a table written only while the reader is
 * opened.
 */
public final class ReaderStates {
    private ReaderStates() {
        throw new AssertionError();
    }

    /**
     * Returns the classes of a module that implement one of some interfaces, abstract ones left out.
     *
     * @param module a class of the module, whose directory or archive is searched
     * @param interfaces the interfaces
     * @return the classes, in the order of their names
     */
    public static List<Class<?>> implementations(Class<?> module, Class<?>... interfaces) throws URISyntaxException,
            IOException {
        var root = Path.of(module.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (!Files.isDirectory(root)) {
            throw new AssertionError(root + " is no directory of classes");
        }
        var found = new ArrayList<Class<?>>();
        try (var files = Files.walk(root)) {
            for (var file : files.filter(path -> path.toString().endsWith(".class")).sorted().toList()) {
                var name = root.relativize(file).toString().replace('\\', '.').replace('/', '.');
                name = name.substring(0, name.length() - ".class".length());
                if (name.equals("module-info") || name.endsWith("package-info")) {
                    continue;
                }
                Class<?> type;
                try {
                    type = Class.forName(name, false, module.getClassLoader());
                } catch (ClassNotFoundException | LinkageError exception) {
                    throw new AssertionError(name, exception);
                }
                if (!type.isInterface() && !Modifier.isAbstract(type.getModifiers())
                        && List.of(interfaces).stream().anyMatch(wanted -> wanted.isAssignableFrom(type))) {
                    found.add(type);
                }
            }
        }
        return found;
    }

    /**
     * Checks a reader class and the class of its state.
     *
     * @param reader the reader class
     * @param named the fields of the reader that change although they are no part of the state, each with the reason
     * @param references a value for each field of an object type of the state that a new state leaves {@code null}
     */
    public static void assertComplete(Class<?> reader, Map<String, String> named, Map<String, Object> references)
            throws IllegalAccessException {
        var loose = new TreeSet<String>();
        var unused = new TreeSet<>(named.keySet());
        Class<?> state = null;
        for (Class<?> type = reader; type != Object.class; type = type.getSuperclass()) {
            for (var field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                if (field.getType() == ReaderCalls.class) {
                    state = (Class<?>) ((ParameterizedType) field.getGenericType()).getActualTypeArguments()[0];
                } else if (unused.remove(field.getName())) {
                    continue;
                } else if (changes(field)) {
                    loose.add(field.getName());
                }
            }
        }
        assertEquals(Set.of(), loose, () -> "fields of " + reader.getSimpleName() + " that may change outside its"
                + " state: move them there, or name them with the reason why an interrupted call may leave them"
                + " changed");
        assertEquals(Set.of(), unused, () -> "fields named for " + reader.getSimpleName() + " that it does not have");
        if (state == null) {
            throw new AssertionError(reader + " runs its calls through no ReaderCalls");
        }
        assertCopies(state, references);
    }

    /**
     * Returns the objects the state of an opened reader refers to, for the types a test cannot create one of.
     *
     * @param reader the reader
     * @return the value of each field of the state that is no primitive and not {@code null}, by name
     */
    public static Map<String, Object> references(Object reader) throws IllegalAccessException {
        var references = new HashMap<String, Object>();
        for (var field : reader.getClass().getDeclaredFields()) {
            if (field.getType() != ReaderCalls.class) {
                continue;
            }
            field.setAccessible(true);
            var state = ((ReaderCalls<?>) field.get(reader)).state();
            for (var held : state.getClass().getDeclaredFields()) {
                held.setAccessible(true);
                if (!Modifier.isStatic(held.getModifiers()) && !Modifier.isFinal(held.getModifiers())
                        && !held.getType().isPrimitive() && held.get(state) != null) {
                    references.put(held.getName(), held.get(state));
                }
            }
        }
        return references;
    }

    private static boolean changes(Field field) {
        var type = field.getType();
        if (!Modifier.isFinal(field.getModifiers())) {
            return true;
        }
        // the content of a cache shows no caller where it was filled; the state classes are the live ones
        return !ReaderState.class.isAssignableFrom(type) && type != ReadAheadCache.class && type != SourceReader.class
                && (type.isArray() || Collection.class.isAssignableFrom(type) && !List.class.equals(type)
                        && !Set.class.equals(type));
    }

    private static <S extends ReaderState<S>> void assertCopies(Class<?> type, Map<String, Object> references)
            throws IllegalAccessException {
        S live = create(type);
        S kept = create(type);
        CopiedState.<S>assertCopiesEveryField(live, kept, ReaderState::copyFrom, Set.of(), references);
    }

    @SuppressWarnings("unchecked")
    private static <S> S create(Class<?> type) {
        try {
            for (var constructor : type.getDeclaredConstructors()) {
                constructor.setAccessible(true);
                if (List.of(constructor.getParameterTypes()).equals(List.of(int.class))) {
                    // the size of its arrays
                    return (S) constructor.newInstance(2);
                }
            }
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            return (S) constructor.newInstance();
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(type + " has no constructor without parameters or with a size", exception);
        }
    }
}

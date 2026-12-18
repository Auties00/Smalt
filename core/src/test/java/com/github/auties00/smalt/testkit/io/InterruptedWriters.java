package com.github.auties00.smalt.testkit.io;

import com.github.auties00.smalt.container.SegmentSink;
import com.github.auties00.smalt.internal.io.CallOutput;
import com.github.auties00.smalt.io.ByteArrayMediaSink;
import com.github.auties00.smalt.io.MediaSink;
import com.github.auties00.smalt.testkit.Throwing;
import org.opentest4j.AssertionFailedError;

import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Checks that the calls of something that writes a {@link MediaSink}, such as a muxer, have their whole effect or none
 * when they are interrupted: made again, they complete the output of an uninterrupted run, and another call made
 * instead completes that of a run without the interrupted one.
 */
public final class InterruptedWriters {
    /**
     * The sink calls at which a run is interrupted when it makes more of them.
     */
    private static final int MOST_POINTS = 48;

    /**
     * The interrupted attempts of a finish committed whole before a sink that refuses most calls lets it through.
     */
    private static final int WHOLE_FINISH_ATTEMPTS = 8;

    private InterruptedWriters() {
        throw new AssertionError();
    }

    /**
     * Opens a writer over a sink.
     *
     * @param <W> the type of the writer
     */
    @FunctionalInterface
    public interface Opener<W> {
        /**
         * Opens the writer.
         *
         * @param sink the sink to write
         * @return the writer
         * @throws Exception if opening fails
         */
        W open(MediaSink sink) throws Exception;
    }

    /**
     * What a writer is asked to do.
     *
     * @param <W> the type of the writer
     * @param opener opens the writer
     * @param setup the calls no other one can stand in for, such as those that declare the tracks
     * @param calls the calls that can be left out, such as those that write a packet
     * @param late one more such call, made in place of an interrupted {@code finish}
     * @param finish the last call
     * @param bulk whether {@code finish} may have handed a sink that cannot seek a part it cannot take back
     * @param caches the fields that may differ after a call that was taken back, as {@code Type.field}, since no caller sees
     * them: scratch memory, capacities
     * @param segmented whether the writer writes segments of its own ({@link SegmentsInSink}), which an interrupted
     * {@code finish} may have written already: the next call writes them again
     * @param wholeFinish whether {@code finish} commits many sink calls as one, taken back whole when one of them is
     * interrupted: under a sink that refuses most calls it is let through after a few attempts, since it would hardly
     * ever end
     */
    public record Scenario<W extends AutoCloseable>(Opener<W> opener, List<Throwing.Consumer<W>> setup,
                                                    List<Throwing.Consumer<W>> calls, Throwing.Consumer<W> late,
                                                    Throwing.Consumer<W> finish, boolean bulk, Set<String> caches,
                                                    boolean segmented, boolean wholeFinish) {
        /**
         * Describes a writer whose finish is not committed whole.
         *
         * @param opener opens the writer
         * @param setup the calls no other one can stand in for
         * @param calls the calls that can be left out
         * @param late one more such call, made in place of an interrupted {@code finish}
         * @param finish the last call
         * @param bulk whether {@code finish} may have handed a sink that cannot seek a part it cannot take back
         * @param caches the fields that may differ after a call that was taken back
         * @param segmented whether the writer writes segments of its own
         */
        public Scenario(Opener<W> opener, List<Throwing.Consumer<W>> setup, List<Throwing.Consumer<W>> calls,
                        Throwing.Consumer<W> late, Throwing.Consumer<W> finish, boolean bulk, Set<String> caches,
                        boolean segmented) {
            this(opener, setup, calls, late, finish, bulk, caches, segmented, false);
        }

        /**
         * Describes a writer of one file.
         *
         * @param opener opens the writer
         * @param setup the calls no other one can stand in for
         * @param calls the calls that can be left out
         * @param late one more such call, made in place of an interrupted {@code finish}
         * @param finish the last call
         * @param bulk whether {@code finish} may have handed a sink that cannot seek a part it cannot take back
         * @param caches the fields that may differ after a call that was taken back
         */
        public Scenario(Opener<W> opener, List<Throwing.Consumer<W>> setup, List<Throwing.Consumer<W>> calls,
                        Throwing.Consumer<W> late, Throwing.Consumer<W> finish, boolean bulk, Set<String> caches) {
            this(opener, setup, calls, late, finish, bulk, caches, false, false);
        }
    }

    /**
     * Interrupts the writer at every call of its sink, or at some of them when there are many.
     *
     * @param <W> the type of the writer
     * @param name what the writer does, for the messages
     * @param scenario the calls to make
     * @param seekable whether the sink is seekable
     * @throws Exception if a call fails otherwise
     */
    public static <W extends AutoCloseable> void assertAtomic(String name, Scenario<W> scenario, boolean seekable)
            throws Exception {
        var plain = new Run<>(name, scenario, seekable);
        plain.repeat();
        var expected = plain.bytes();
        var total = plain.sink.calls();
        for (var point = 1; point <= total; point += total <= MOST_POINTS || point > total - 12 ? 1
                : 1 + total / MOST_POINTS) {
            for (var moment : InterruptedSink.Moment.values()) {
                for (var count = 1; count <= 3; count++) {
                    var label = name + (seekable ? ", seekable" : ", stream") + ", " + count + " calls from " + point
                            + " of " + total + " interrupted " + moment;
                    var repeated = new Run<>(label + ", repeated", scenario, seekable);
                    repeated.sink.arm(point, count, moment);
                    repeated.repeat();
                    assertArrayEquals(expected, repeated.bytes(), repeated.name);
                    var replaced = new Run<>(label + ", another call instead", scenario, seekable);
                    replaced.sink.arm(point, count, moment);
                    var left = replaced.replace();
                    if (left != null) {
                        var without = new Run<>(label + ", plain run without the calls", scenario, seekable);
                        without.make(left);
                        assertArrayEquals(without.bytes(), replaced.bytes(), replaced.name);
                    }
                }
            }
        }
        if (scenario.bulk && seekable || scenario.segmented) {
            // a copy or a segment that begins again after each interrupt would hardly ever end
            return;
        }
        for (var every = 2; every <= 4; every++) {
            var run = new Run<>(name + ", one in " + every + " sink calls passes", scenario, seekable);
            run.sink.armEvery(every);
            run.every = true;
            run.repeat();
            assertArrayEquals(expected, run.bytes(), run.name);
        }
    }

    /**
     * One output.
     */
    private static final class Run<W extends AutoCloseable> {
        private final String name;

        private final Scenario<W> scenario;

        private final ByteArrayMediaSink memory = MediaSink.memory();

        private final InterruptedSink sink;

        /**
         * Whether the last call returned with the interrupt status set, so that it may owe the sink bytes.
         */
        private boolean owing;

        /**
         * Whether the sink refuses most calls at random.
         */
        private boolean every;

        private Run(String name, Scenario<W> scenario, boolean seekable) {
            this.name = name;
            this.scenario = scenario;
            this.sink = new InterruptedSink(memory, seekable);
        }

        private byte[] bytes() {
            return memory.toByteArray();
        }

        private void repeat() throws Exception {
            var calls = new ArrayList<>(scenario.setup);
            calls.addAll(scenario.calls);
            calls.add(scenario.finish);
            make(calls);
        }

        private void make(List<Throwing.Consumer<W>> calls) throws Exception {
            try (var writer = scenario.opener.open(sink)) {
                for (var call : calls) {
                    insist(writer, call);
                }
                assertEquals(memory.size(), memory.position(), name + ": the sink is at the end");
            } finally {
                Thread.interrupted();
            }
        }

        private void insist(W writer, Throwing.Consumer<W> call) throws Exception {
            for (var failed = 1; !attempt(writer, call); failed++) {
                if (every && scenario.wholeFinish && call == scenario.finish && failed == WHOLE_FINISH_ATTEMPTS) {
                    // a finish committed whole begins again after each interrupt, and would hardly ever end
                    sink.armEvery(0);
                }
            }
        }

        /**
         * Makes a call whose interrupt must leave the writer and the sink as they were.
         *
         * @return whether the call was made, rather than interrupted
         */
        private boolean attempt(W writer, Throwing.Consumer<W> call) throws Exception {
            var last = call == scenario.finish;
            var before = last ? state(writer, scenario.caches) : null;
            var bytes = last ? bytes() : null;
            var owing = this.owing;
            this.owing = false;
            try {
                call.accept(writer);
                this.owing = Thread.currentThread().isInterrupted();
                return true;
            } catch (InterruptedException interrupt) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new AssertionFailedError(name + ": the interrupt status is set after the throw", interrupt);
                }
                this.owing = owing;
                if (last && !(scenario.bulk && !sink.isSeekable())) {
                    assertSame(before, state(writer, scenario.caches));
                    // what an earlier call owed may have reached the sink
                    if (!owing && !scenario.segmented) {
                        assertArrayEquals(bytes, bytes(), name + ": the bytes after an interrupted finish()");
                    }
                }
                return false;
            }
        }

        private void assertSame(Map<String, String> before, Map<String, String> after) {
            var changed = new TreeMap<String, String>();
            before.forEach((path, value) -> changed.put(path, value + " -> " + after.get(path)));
            after.forEach((path, value) -> changed.putIfAbsent(path, "nothing -> " + value));
            changed.keySet().removeIf(path -> Objects.equals(before.get(path), after.get(path)));
            assertEquals(Map.of(), changed, () -> name + ": an interrupted finish() changed the state, in the fields "
                    + fields(changed.keySet(), before, after));
        }

        /**
         * Names the fields of the paths, as {@code Type.field} like the caches of a scenario, by the type of the object
         * that holds each (its class, which may be a subclass of the one that declares the field).
         */
        private static Set<String> fields(Set<String> paths, Map<String, String> before, Map<String, String> after) {
            var fields = new TreeSet<String>();
            for (var path : paths) {
                var plain = path.replaceAll("\\[[0-9]+]", "");
                var dot = plain.lastIndexOf('.');
                if (dot < 0) {
                    continue;
                }
                var holder = path.substring(0, path.lastIndexOf('.'));
                var type = before.getOrDefault(holder, after.get(holder));
                fields.add((type == null ? "?" : type) + "." + plain.substring(dot + 1));
            }
            return fields;
        }

        /**
         * Makes the next call instead of one that was interrupted.
         *
         * @return the calls that were made, or {@code null} when every call was, or when none can follow
         */
        private List<Throwing.Consumer<W>> replace() throws Exception {
            var made = new ArrayList<>(scenario.setup);
            var left = false;
            try (var writer = scenario.opener.open(sink)) {
                for (var call : scenario.setup) {
                    insist(writer, call);
                }
                for (var call : scenario.calls) {
                    if (attempt(writer, call)) {
                        made.add(call);
                    } else {
                        left = true;
                    }
                }
                if (!attempt(writer, scenario.finish)) {
                    left = true;
                    if (scenario.bulk && !sink.isSeekable() && memory.size() > 0) {
                        try {
                            insist(writer, scenario.late);
                            made.add(scenario.late);
                        } catch (IllegalStateException expected) {
                            // the stream has a part of the file: only finish() can follow
                        }
                    } else {
                        insist(writer, scenario.late);
                        made.add(scenario.late);
                    }
                    insist(writer, scenario.finish);
                }
                assertThrows(IllegalStateException.class, () -> insist(writer, scenario.finish),
                        name + ": a second finish()");
            } finally {
                Thread.interrupted();
            }
            made.add(scenario.finish);
            return left ? made : null;
        }
    }

    /**
     * Describes everything an object of this library refers to, so that two states of it can be compared.
     *
     * @param object the object
     * @param ignored the fields left out, as {@code Type.field}
     * @return the value of each field and element, by its path
     */
    public static Map<String, String> state(Object object, Set<String> ignored) throws IllegalAccessException {
        var values = new TreeMap<String, String>();
        describe("", object, values, new IdentityHashMap<>(), ignored);
        return values;
    }

    private static void describe(String path, Object value, Map<String, String> values,
                                 IdentityHashMap<Object, String> seen, Set<String> ignored)
            throws IllegalAccessException {
        if (value == null || value instanceof Number || value instanceof Boolean || value instanceof Character
                || value instanceof CharSequence && !(value instanceof StringBuilder) || value instanceof Enum<?>) {
            values.put(path, String.valueOf(value));
            return;
        }
        if (value instanceof MediaSink || value instanceof SegmentSink || value instanceof Class<?>
                || value instanceof CallOutput
                || value.getClass().isHidden() || value.getClass().isSynthetic()) {
            return;
        }
        var known = seen.putIfAbsent(value, path);
        if (known != null) {
            values.put(path, "-> " + known);
            return;
        }
        if (value.getClass().isArray()) {
            var length = Array.getLength(value);
            values.put(path, value.getClass().getComponentType().getSimpleName() + "[" + length + "]"
                    + (value.getClass().getComponentType().isPrimitive() ? " " + hash(value, length) : ""));
            for (var index = 0; index < length && !value.getClass().getComponentType().isPrimitive(); index++) {
                describe(path + "[" + index + "]", Array.get(value, index), values, seen, ignored);
            }
        } else if (value instanceof Collection<?> collection) {
            var index = 0;
            values.put(path, "size " + collection.size());
            for (var element : collection) {
                describe(path + "[" + index++ + "]", element, values, seen, ignored);
            }
        } else if (value instanceof Map<?, ?> map) {
            values.put(path, "size " + map.size());
            var index = 0;
            for (var entry : map.entrySet()) {
                describe(path + ".key" + index, entry.getKey(), values, seen, ignored);
                describe(path + ".value" + index++, entry.getValue(), values, seen, ignored);
            }
        } else if (value instanceof Optional<?> optional) {
            describe(path, optional.orElse(null), values, seen, ignored);
        } else if (value instanceof Throwable throwable) {
            // a failure kept for a later call: its type and message tell it apart, its stack is no state
            values.put(path, throwable.getClass().getName() + ": " + throwable.getMessage());
        } else if (!value.getClass().getName().startsWith("com.github.auties00.smalt.")) {
            values.put(path, value.getClass().getName());
        } else {
            values.put(path, value.getClass().getSimpleName());
            for (Class<?> type = value.getClass(); type != Object.class; type = type.getSuperclass()) {
                for (var field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())
                            || ignored.contains(type.getSimpleName() + "." + field.getName())) {
                        continue;
                    }
                    field.setAccessible(true);
                    describe(path + "." + field.getName(), field.get(value), values, seen, ignored);
                }
            }
        }
    }

    private static int hash(Object array, int length) {
        var hash = 1;
        for (var index = 0; index < length; index++) {
            hash = 31 * hash + Objects.hashCode(Array.get(array, index));
        }
        return hash;
    }
}

package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.aot.TrainingFamily;
import com.github.auties00.smalt.aot.internal.WorkloadFactory;
import com.github.auties00.smalt.aot.internal.Workloads;
import com.github.auties00.smalt.testkit.harness.Json;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The JVM that runs the workloads of a family with a {@code Blackhole} that also calls {@link #record} and with
 * workloads that call {@link #called} and {@link #read}, and prints what each of them produced.
 */
public final class Produced {
    /** Some calls come at the second packet or frame only, and the first may be at the time zero. */
    private static final int ROUNDS = 3;

    private static final StackWalker WALKER = StackWalker.getInstance();

    /** What the workload this thread runs did, together with the threads it started. */
    private static final ThreadLocal<Notes> NOTES = new InheritableThreadLocal<>() {
        @Override
        protected Notes initialValue() {
            return new Notes();
        }
    };

    private static final class Notes {
        /** The values other than zero at each place that hands over a result. */
        private final Map<String, Integer> places = new TreeMap<>();
        /** The calls into Smalt before the last result of each place. */
        private final Map<String, Long> callsBefore = new HashMap<>();
        /** The places that handed over a result after a new call into Smalt. */
        private final Set<String> worked = new TreeSet<>();
        /** The methods that read one packet or picture after the other, and whether they ever came to the end. */
        private final Map<String, Boolean> ended = new TreeMap<>();
        private final AtomicLong calls = new AtomicLong();
    }

    private Produced() {
        throw new AssertionError();
    }

    /** Notes a result; called by the changed {@code Blackhole}. */
    public static void record(long value) {
        var caller = WALKER.walk(frames -> frames.skip(2).findFirst()).orElseThrow();
        var place = caller.getClassName().replaceFirst(".*\\.", "") + ":" + caller.getLineNumber();
        var notes = NOTES.get();
        synchronized (notes) {
            notes.places.merge(place, value == 0 ? 0 : 1, Integer::sum);
            var calls = notes.calls.get();
            var before = notes.callsBefore.put(place, calls);
            if (calls > (before == null ? 0 : before)) {
                notes.worked.add(place);
            }
        }
    }

    /** Notes a call of a workload into the rest of Smalt; called by the changed workloads. */
    public static void called() {
        NOTES.get().calls.incrementAndGet();
    }

    /** Notes what a reader answered a workload; called by the changed workloads. */
    public static void read(Object answer) {
        var caller = WALKER.walk(frames -> frames.skip(1).findFirst()).orElseThrow();
        var notes = NOTES.get();
        synchronized (notes) {
            notes.ended.merge(caller.getClassName().replaceFirst(".*\\.", "") + "." + caller.getMethodName(),
                    answer == null, Boolean::logicalOr);
        }
    }

    /** The conversions of capture write to arrays of their own and hand over nothing: notes the ends of the outputs. */
    private static void converted() throws ReflectiveOperationException {
        var type = Class.forName("com.github.auties00.smalt.capture.internal.convert.CaptureTrainingRound");
        for (var name : new String[]{"Y", "U", "V"}) {
            var field = type.getDeclaredField(name);
            field.setAccessible(true);
            var output = (byte[]) field.get(null);
            // the input is random, so a row of zeros was not written
            var sum = 0;
            for (var i = output.length - 320; i < output.length; i++) {
                sum += output[i] & 0xFF;
            }
            var notes = NOTES.get();
            notes.places.put("CaptureTrainingRound:" + name, sum == 0 ? 0 : 1);
            notes.worked.add("CaptureTrainingRound:" + name);
        }
    }

    static void main(String[] arguments) throws Exception {
        var family = TrainingFamily.valueOf(arguments[0]);
        var part = Integer.parseInt(arguments[1]);
        var parts = Integer.parseInt(arguments[2]);
        var result = new LinkedHashMap<String, Object>();
        // the setups of a family encode for minutes
        try (var executor = Executors.newFixedThreadPool(2)) {
            var entries = new LinkedHashMap<String, Future<Map<String, Object>>>();
            var place = 0;
            for (var factory : Workloads.of(family)) {
                if (place++ % parts == part) {
                    entries.put(factory.name(), executor.submit(() -> run(factory, family)));
                }
            }
            for (var entry : entries.entrySet()) {
                result.put(entry.getKey(), entry.getValue().get());
            }
        }
        System.out.println();
        System.out.println(Child.RESULT + Json.write(result));
    }

    private static Map<String, Object> run(WorkloadFactory factory, TrainingFamily family) {
        var entry = new LinkedHashMap<String, Object>();
        try {
            var workload = factory.create();
            // what the setup does is not the work of a round
            NOTES.set(new Notes());
            for (var round = 0; round < ROUNDS; round++) {
                workload.round();
            }
            if (family == TrainingFamily.CAPTURE) {
                converted();
            }
        } catch (Exception | LinkageError | AssertionError failure) {
            entry.put("failure", failure.toString());
        }
        var notes = NOTES.get();
        entry.put("places", notes.places);
        entry.put("idle", notes.places.keySet().stream().filter(place -> !notes.worked.contains(place)).toList());
        entry.put("unended", notes.ended.entrySet().stream().filter(method -> !method.getValue())
                .map(Map.Entry::getKey).toList());
        NOTES.remove();
        return entry;
    }
}

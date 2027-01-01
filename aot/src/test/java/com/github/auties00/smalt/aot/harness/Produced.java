package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.aot.TrainingFamily;
import com.github.auties00.smalt.aot.internal.WorkloadFactory;
import com.github.auties00.smalt.aot.internal.Workloads;
import com.github.auties00.smalt.testkit.harness.ContentDigest;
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
        /** What Smalt answered at each call of a workload: the number of answers and the sum of what they say. */
        private final Map<String, long[]> answers = new TreeMap<>();
        /** The different answers of each call, as far as they are few: what shows one right by another way needs them. */
        private final Map<String, Set<String>> kinds = new TreeMap<>();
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

    /** The files that workloads got from Smalt or gave to it, by their digests, and the directory they go to. */
    private static final Set<Long> FILES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final String DIRECTORY = System.getProperty("smalt.harness.training.files", "");

    /** More of one kind show nothing new, and larger ones take the judges too long. */
    private static final int MOST_KINDS = 24, MOST_FILES = 400, MOST_BYTES = 8_000_000;

    /**
     * Notes everything that Smalt answered a workload, and what it wrote into the arrays it was given; called by the
     * changed workloads.
     *
     * @param value the answer, or an array that was an argument
     * @param place the call, by its class and method, its rank in them and what it calls
     */
    public static void answered(Object value, String place) {
        var digest = ContentDigest.of(value);
        if (digest == 0) {
            return;
        }
        var notes = NOTES.get();
        synchronized (notes) {
            var answers = notes.answers.computeIfAbsent(place, _ -> new long[2]);
            // the workers of a workload come in any order, so the order is not part of the sum
            answers[0]++;
            var kinds = notes.kinds.computeIfAbsent(place, _ -> new TreeSet<>());
            if (kinds.size() <= MOST_KINDS) {
                kinds.add(Long.toHexString(digest));
            }
            answers[1] += digest * 0x9E3779B97F4A7C15L ^ digest >>> 29;
        }
        if (value instanceof byte[] bytes) {
            keep(bytes, digest);
        }
    }

    public static void answered(long value, String place) {
        answered((Object) value, place);
    }

    public static void answered(int value, String place) {
        answered((Object) value, place);
    }

    public static void answered(float value, String place) {
        answered((Object) value, place);
    }

    public static void answered(double value, String place) {
        answered((Object) value, place);
    }

    private static void keep(byte[] bytes, long digest) {
        var extension = DIRECTORY.isEmpty() || bytes.length > MOST_BYTES ? null : TrainingFiles.extension(bytes);
        if (extension == null || FILES.size() >= MOST_FILES || !FILES.add(digest)) {
            return;
        }
        try {
            java.nio.file.Files.write(java.nio.file.Path.of(DIRECTORY, Long.toHexString(digest) + "." + extension), bytes);
        } catch (java.io.IOException failed) {
            throw new IllegalStateException(failed);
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
            // what the setup does is not the work of a round, but what it gets from Smalt has to be right too
            var setup = NOTES.get();
            NOTES.set(new Notes());
            setup.answers.forEach((place, answers) -> NOTES.get().answers.put("setup " + place, answers));
            setup.kinds.forEach((place, kinds) -> NOTES.get().kinds.put("setup " + place, kinds));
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
        var answers = new TreeMap<String, String>();
        notes.answers.forEach((place, values) -> answers.put(place, values[0] + " " + Long.toHexString(values[1])));
        entry.put("answers", answers);
        var kinds = new TreeMap<String, String>();
        notes.kinds.forEach((place, digests) -> kinds.put(place, digests.size() > MOST_KINDS ? "many" : String.join(" ", digests)));
        entry.put("kinds", kinds);
        NOTES.remove();
        return entry;
    }
}

package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.aot.SmaltTraining;
import com.github.auties00.smalt.aot.TrainingOptions;
import com.github.auties00.smalt.aot.TrainingWorkload;
import com.github.auties00.smalt.testkit.harness.Json;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** The JVM a training runs in: {@code <kind>}, one of the cases of {@link UselessRunTest}. */
final class Training {
    /** The package of the work below, which holds nothing else that a training runs. */
    static final String TRACKED = Training.class.getPackageName();

    private static int state = 1;

    private Training() {
        throw new AssertionError();
    }

    static void main(String[] arguments) {
        var kind = arguments[0];
        var options = TrainingOptions.builder().families(Set.of()).workloads(workloads(kind))
                .trackedPackages(List.of(kind.equals("tracked-nothing") ? "com.example.absent" : TRACKED))
                .maxDuration(Duration.ofSeconds(90)).build();
        var result = new LinkedHashMap<String, Object>();
        result.put("jfr", ModuleLayer.boot().findModule("jdk.jfr").isPresent());
        try {
            var report = SmaltTraining.train(options);
            result.put("rounds", report.rounds());
            result.put("skipped", report.skipped());
            result.put("cycles", report.cycles());
            result.put("converged", report.converged());
            result.put("summary", report.summary());
        } catch (RuntimeException refused) {
            result.put("thrown", refused.toString());
        }
        System.out.println();
        System.out.println(Child.RESULT + Json.write(result));
    }

    private static List<TrainingWorkload> workloads(String kind) {
        return switch (kind) {
            case "setups-fail" -> List.of(
                    TrainingWorkload.deferred("no-device", () -> {
                        throw new IllegalStateException("cause one");
                    }),
                    TrainingWorkload.deferred("no-library", () -> {
                        throw new UnsatisfiedLinkError("cause two");
                    }));
            case "rounds-throw" -> List.of(
                    TrainingWorkload.of("first", () -> {
                        throw new IllegalStateException("cause one");
                    }),
                    TrainingWorkload.of("second", () -> {
                        throw new AssertionError("cause two");
                    }));
            case "rounds-throw-later" -> List.of(failingAfter(1, "first", "cause one"),
                    failingAfter(1, "second", "cause two"));
            case "one-fails" -> List.of(TrainingWorkload.deferred("no-device", () -> {
                throw new IllegalStateException("cause one");
            }), TrainingWorkload.of("work", Training::work));
            case "empty-workload" -> List.of(TrainingWorkload.of("nothing", () -> {
            }));
            default -> List.of(TrainingWorkload.of("work", Training::work));
        };
    }

    private static TrainingWorkload failingAfter(int good, String name, String cause) {
        var rounds = new int[1];
        return TrainingWorkload.of(name, () -> {
            if (rounds[0]++ == good) {
                throw new IllegalStateException(cause);
            }
        });
    }

    /** Runs a method often enough for the optimizing compiler to compile it in the first cycles. */
    private static void work() {
        for (var i = 0; i < 200_000; i++) {
            state = step(state, i);
        }
    }

    private static int step(int value, int i) {
        for (var bit = 0; bit < 8; bit++) {
            value = (value >>> 1) ^ ((value ^ i) & 1) * 0xEDB88320;
        }
        return value;
    }
}

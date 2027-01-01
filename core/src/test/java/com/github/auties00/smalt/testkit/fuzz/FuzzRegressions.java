package com.github.auties00.smalt.testkit.fuzz;

import com.github.auties00.smalt.testkit.Skip;
import org.junit.jupiter.api.DynamicContainer;
import org.junit.jupiter.api.DynamicNode;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.function.Executable;
import org.opentest4j.TestAbortedException;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Replays the seeds and the saved findings of fuzz targets as plain tests.
 *
 * <p>For every fuzz test method (a method annotated with Jazzer's {@code @FuzzTest}) of the given classes, the
 * replay runs every seed of {@link FuzzSeeds#directory} and every input saved under {@code
 * src/test/resources/fuzz-regressions/<Class>/<method>/}, each under a deadline of {@link #DEADLINE}. A seed
 * named {@code valid-*} must be accepted by every step of the target and produce at least one output
 * ({@link FuzzRun#output()}), and every target must have one, so a target that silently rejects or ignores
 * everything fails. Replays are thorough ({@link Fuzz#thorough(boolean)}): every sampled step runs. The replay
 * does not need Jazzer's agent.
 */
public final class FuzzRegressions {
    /** The deadline of one input, generous for a cold JIT on a slow runner. */
    public static final Duration DEADLINE = Duration.ofSeconds(60);

    /** The directory of the saved findings among the test resources. */
    public static final String DIRECTORY = "fuzz-regressions";

    private static final String FUZZ_TEST = "com.code_intelligence.jazzer.junit.FuzzTest";

    private FuzzRegressions() {
        throw new AssertionError();
    }

    /**
     * Returns the replay tests of the fuzz targets of some classes.
     *
     * @param fuzzClasses the classes declaring fuzz tests, each with a no-argument constructor
     * @return one container per fuzz test method
     */
    public static Stream<DynamicNode> replay(Class<?>... fuzzClasses) throws IOException {
        return replay(Set.of(), fuzzClasses);
    }

    /**
     * Returns the replay tests of the fuzz targets of some classes, some of which have no valid seed yet.
     *
     * @param partial the targets, as {@code Class.method}, whose seeds need not include a valid one because no
     * small valid input of their format is available; each must still have a seed
     * @param fuzzClasses the classes declaring fuzz tests, each with a no-argument constructor
     * @return one container per fuzz test method
     */
    public static Stream<DynamicNode> replay(Set<String> partial, Class<?>... fuzzClasses) throws IOException {
        return replay(partial, DEADLINE, fuzzClasses);
    }

    /**
     * Returns the replay tests of the fuzz targets of some classes, with a deadline of their own.
     *
     * @param partial the targets, as {@code Class.method}, whose seeds need not include a valid one
     * @param deadline the deadline of one input
     * @param fuzzClasses the classes declaring fuzz tests, each with a no-argument constructor
     * @return one container per fuzz test method
     */
    public static Stream<DynamicNode> replay(Set<String> partial, Duration deadline, Class<?>... fuzzClasses)
            throws IOException {
        var nodes = new ArrayList<DynamicNode>();
        for (var fuzzClass : fuzzClasses) {
            var methods = Arrays.stream(fuzzClass.getDeclaredMethods())
                    .filter(FuzzRegressions::isFuzzTest)
                    .sorted(Comparator.comparing(Method::getName))
                    .toList();
            if (methods.isEmpty()) {
                throw new IllegalArgumentException(fuzzClass.getName() + " declares no fuzz test");
            }
            for (var method : methods) {
                var name = fuzzClass.getSimpleName() + "." + method.getName();
                nodes.add(DynamicContainer.dynamicContainer(name, tests(fuzzClass, method, deadline, partial.contains(name))));
            }
        }
        return nodes.stream();
    }

    /**
     * Lists the fuzz test methods of a class.
     *
     * @param fuzzClass the class
     * @return the names of its fuzz test methods
     */
    public static List<String> fuzzTests(Class<?> fuzzClass) {
        return Arrays.stream(fuzzClass.getDeclaredMethods())
                .filter(FuzzRegressions::isFuzzTest)
                .map(Method::getName)
                .sorted()
                .toList();
    }

    private static boolean isFuzzTest(Method method) {
        return Arrays.stream(method.getAnnotations())
                .anyMatch(annotation -> annotation.annotationType().getName().equals(FUZZ_TEST));
    }

    private static Stream<DynamicNode> tests(Class<?> fuzzClass, Method method, Duration deadline, boolean partial)
            throws IOException {
        var seeds = files(FuzzSeeds.directory(fuzzClass, method.getName()));
        var findings = files(Path.of("src", "test", "resources", DIRECTORY, fuzzClass.getSimpleName(), method.getName()));
        var tests = new ArrayList<DynamicNode>();
        var count = new Count();
        if (partial) {
            tests.add(DynamicTest.dynamicTest("has a seed", () -> assertFalse(seeds.isEmpty(),
                    "no seed in " + FuzzSeeds.directory(fuzzClass, method.getName()))));
        } else {
            tests.add(DynamicTest.dynamicTest("has a valid seed", () -> assertTrue(
                    seeds.stream().anyMatch(seed -> seed.getFileName().toString().startsWith(FuzzSeeds.VALID)),
                    "no " + FuzzSeeds.VALID + "* seed in " + FuzzSeeds.directory(fuzzClass, method.getName()))));
        }
        for (var seed : seeds) {
            var valid = seed.getFileName().toString().startsWith(FuzzSeeds.VALID);
            tests.add(DynamicTest.dynamicTest("seed " + seed.getFileName(), seed.toUri(), () -> count.input(() -> {
                var run = invoke(fuzzClass, method, deadline, Files.readAllBytes(seed));
                if (valid) {
                    assertTrue(run.fullyAccepted() && run.outputs() > 0, run::toString);
                }
            })));
        }
        for (var finding : findings) {
            tests.add(DynamicTest.dynamicTest("finding " + finding.getFileName(), finding.toUri(),
                    () -> count.input(() -> invoke(fuzzClass, method, deadline, Files.readAllBytes(finding)))));
        }
        // the tests of a target run one after the other, in this order
        tests.add(DynamicTest.dynamicTest("every input was run", () -> count.state(seeds.size() + findings.size())));
        return tests.stream();
    }

    /** Counts what became of the inputs of a target, so that a replay that ran none of them, or not all, is not clean. */
    static final class Count {
        private final Map<String, Integer> skipped = new TreeMap<>();
        private int run;

        /** Runs an input. One that ends with a bug that is known was run; other skips are counted by their reason. */
        void input(Executable input) throws Throwable {
            try {
                input.execute();
                run++;
            } catch (TestAbortedException aborted) {
                var reason = String.valueOf(Skip.reasonOf(aborted.getMessage()));
                if (reason.equals("input:known-bug")) {
                    run++;
                } else {
                    skipped.merge(reason, 1, Integer::sum);
                }
                throw aborted;
            } catch (Throwable failure) {
                run++;
                throw failure;
            }
        }

        /** Fails if an input is missing, or if none was run; skips if a tool was missing for some. */
        void state(int planned) {
            var left = skipped.values().stream().mapToInt(Integer::intValue).sum();
            var line = "planned " + planned + ", run " + run + ", skipped " + left + (left == 0 ? "" : " " + skipped)
                    + ", never ended " + (planned - run - left);
            System.out.println(line);
            assertTrue(planned == run + left, line);
            if (left > 0) {
                // a build without the outside tools goes on, as everywhere (Skip). Where some are required, as in CI, a tool
                // that the replay needs and nobody installed or listed is as bad as a broken one
                assertTrue(Skip.setting("smalt.test.requireOracles", "SMALT_TEST_REQUIRE_ORACLES").isBlank()
                        || skipped.keySet().stream().noneMatch(reason -> reason.startsWith("oracle:")), line);
                throw Skip.now(skipped.keySet().iterator().next(), line);
            }
            assertTrue(run > 0, line);
        }
    }

    private static FuzzRun invoke(Class<?> fuzzClass, Method method, Duration deadline, byte[] input) {
        return assertTimeoutPreemptively(deadline, () -> {
            Fuzz.clear();
            Fuzz.thorough(true);
            try {
                var constructor = fuzzClass.getDeclaredConstructor();
                constructor.setAccessible(true);
                method.setAccessible(true);
                method.invoke(constructor.newInstance(), (Object) input);
            } catch (InvocationTargetException exception) {
                throw exception.getCause();
            } finally {
                Fuzz.thorough(false);
            }
            var run = Fuzz.last();
            assertFalse(run.isEmpty(), "the fuzz test did not start a run");
            // a replay that left a check out must not look like one that ran them all
            assertEquals(List.of(), run.get().leftOut(), "the checks a replay left out");
            return run.get();
        });
    }

    private static List<Path> files(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) {
            return List.of();
        }
        try (var stream = Files.list(directory)) {
            return stream.filter(Files::isRegularFile).sorted().toList();
        }
    }
}

package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.testkit.Scratch;
import com.github.auties00.smalt.testkit.harness.Case;
import com.github.auties00.smalt.testkit.harness.CaseRun;
import com.github.auties00.smalt.testkit.harness.Check;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

/**
 * The whole way of the README: train and write a cache, then start an application with it. The JVM is the judge: with
 * {@code -XX:AOTMode=on} it does not start when it cannot use the cache, and its log names where each class came from.
 */
@Tag("harness")
@Tag("harness-training")
@DisplayName("A training run writes a cache that is used")
class CacheTest {
    private static final String VECTOR = "--add-modules=jdk.incubator.vector";

    @TestFactory
    @DisplayName("an application starts with the cache, and its classes come from there")
    Stream<DynamicTest> cache() throws Exception {
        return Check.of(CacheTest.class).cases("cache", List.of(new Case<>("jars", "vector", List.of(VECTOR)),
                new Case<>("jars", "no-vector", List.<String>of())), CacheTest::judge);
    }

    private static void judge(List<String> modules, CaseRun run) throws Exception {
        var directory = Files.createTempDirectory(Scratch.directory("harness-cache"), "run-").toAbsolutePath();
        var jars = jars(directory);
        var cache = directory.resolve("app.aot");
        // the command line of the README
        var options = new ArrayList<>(List.of("-Xbatch", "-XX:AOTCacheOutput=" + cache,
                "--enable-native-access=ALL-UNNAMED"));
        options.addAll(modules);
        var training = Child.run(Map.of("JDK_AOT_VM_OPTIONS", "-XX:+BackgroundCompilation"), jars, options,
                "com.github.auties00.smalt.aot.SmaltTraining", "--families", "image", "--modes", "realtime",
                "--max-seconds", "20", "--then", CachedApplication.class.getName());
        var summary = training.output().stream().filter(line -> line.matches("smalt-aot: \\d+ workloads.*")).findFirst()
                .orElse("no summary");
        run.measure("training", summary);
        run.measure("judge", "-XX:AOTMode=on, -Xlog:class+load");
        run.expect("trains", training.exit() == 0 && Files.exists(cache) && !summary.contains(" 0 rounds")
                && summary.contains(", 0 skipped"), "exit code " + training.exit() + ", " + summary + ", cache "
                + (Files.exists(cache) ? "written" : "missing") + ": " + training.tail());
        if (!Files.exists(cache)) {
            return;
        }
        run.measure("cache.bytes", Files.size(cache));
        var plain = start(jars, modules, List.of("-XX:AOTMode=off"));
        if (plain.exit() != 0) {
            throw new IllegalStateException("the application fails without a cache: " + plain.tail());
        }
        var cached = start(jars, modules, List.of("-XX:AOTCache=" + cache, "-XX:AOTMode=on"));
        run.expect("used", cached.exit() == 0, "the JVM refuses the cache: " + cached.tail());
        if (cached.exit() != 0) {
            return;
        }
        run.expect("same-result", cached.result().equals(plain.result()), cached.result() + " with the cache, "
                + plain.result() + " without");
        var before = fromJars(plain);
        var after = fromJars(cached);
        run.measure("classes.plain", before);
        run.measure("classes.cached", after);
        if (before < 100) {
            throw new IllegalStateException("only " + before + " classes of Smalt in the log of the plain start");
        }
        // the training ran this application too, so the cache has seen each of its classes; the JVM leaves out those
        // it cannot archive, which are the exception
        run.atMost("fewer", after, before / 10, "a tenth of the " + before + " classes loaded from jars without a "
                + "cache");
        try (var files = Files.walk(directory)) {
            for (var file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(file);
            }
        }
    }

    private static Child start(String jars, List<String> modules, List<String> cache) throws Exception {
        var options = new ArrayList<>(List.of("-Xlog:class+load:stdout", "--enable-native-access=ALL-UNNAMED"));
        options.addAll(modules);
        options.addAll(cache);
        return Child.run(Map.of(), jars, options, CachedApplication.class.getName());
    }

    /** Counts Smalt's classes that were read from a jar. */
    private static long fromJars(Child child) {
        return child.output().stream().filter(line -> line.contains(" com.github.auties00.smalt.")
                && line.contains("source: ") && line.contains(".jar")).count();
    }

    /** Packs each directory of the class path into a jar, since a cache takes no classes from directories. */
    private static String jars(Path directory) throws IOException {
        var jars = new ArrayList<String>();
        for (var entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            var classes = Path.of(entry);
            if (!Files.isDirectory(classes)) {
                if (Files.isRegularFile(classes)) {
                    jars.add(entry);
                }
                continue;
            }
            // of the tests, the application needs its own directory only
            if (entry.contains("test-classes") && !Files.exists(classes.resolve(CachedApplication.class.getName()
                    .replace('.', '/') + ".class"))) {
                continue;
            }
            var jar = directory.resolve(classes.toAbsolutePath().getParent().getParent().getFileName() + "-"
                    + classes.getFileName() + ".jar");
            try (var out = new JarOutputStream(Files.newOutputStream(jar)); var files = Files.walk(classes)) {
                for (var file : files.filter(Files::isRegularFile).toList()) {
                    out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\', '/')));
                    Files.copy(file, out);
                    out.closeEntry();
                }
            }
            jars.add(jar.toString());
        }
        return String.join(File.pathSeparator, jars);
    }
}

package com.github.auties00.smalt.aot.harness;

import com.github.auties00.smalt.testkit.ChildJvm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A JVM of its own that ran a class to its end.
 *
 * @param exit its exit code
 * @param output what it printed, on both streams
 */
record Child(int exit, List<String> output) {
    /** What the line with the result of a child starts with. */
    static final String RESULT = "RESULT ";

    private static final int MINUTES = Integer.parseInt(System.getenv().getOrDefault("SMALT_HARNESS_MINUTES", "30"));

    /**
     * Runs a class.
     *
     * @param environment additions to the environment
     * @param classPath the class path
     * @param options the options of the JVM
     * @param type the class
     * @param arguments its arguments
     */
    static Child run(Map<String, String> environment, String classPath, List<String> options, String type,
                     String... arguments) throws IOException, InterruptedException {
        var command = new ArrayList<String>();
        command.add(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(ChildJvm.cpuArgs());
        command.add("-Xmx1g");
        // vectors are off by default on Windows, and an encoder without them takes minutes for what follows
        command.add("-Dsmalt.simd=true");
        command.addAll(options);
        command.addAll(List.of("-cp", classPath, type));
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(environment);
        var process = builder.start();
        var late = new AtomicBoolean();
        var watchdog = Thread.ofVirtual().start(() -> {
            try {
                if (!process.waitFor(MINUTES, TimeUnit.MINUTES)) {
                    late.set(true);
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        try (var reader = process.inputReader(StandardCharsets.UTF_8)) {
            var output = reader.lines().toList();
            var exit = process.waitFor();
            if (late.get()) {
                throw new IllegalStateException(type + " " + String.join(" ", arguments) + " was stopped after "
                        + MINUTES + " minutes");
            }
            return new Child(exit, output);
        } finally {
            watchdog.interrupt();
            process.destroyForcibly();
        }
    }

    /** {@return the result the class printed} */
    String result() {
        return output.stream().filter(line -> line.contains(RESULT)).findFirst().map(line ->
                line.substring(line.indexOf(RESULT) + RESULT.length())).orElseThrow(() -> new IllegalStateException(
                        "the JVM ended with " + exit + " and without a result: " + tail()));
    }

    /** {@return the lines about its failure, or else the last ones it printed} */
    List<String> tail() {
        for (var line = 0; line < output.size(); line++) {
            if (output.get(line).startsWith("Exception in thread")) {
                return output.subList(line, Math.min(output.size(), line + 15));
            }
        }
        return output.subList(Math.max(0, output.size() - 15), output.size());
    }
}

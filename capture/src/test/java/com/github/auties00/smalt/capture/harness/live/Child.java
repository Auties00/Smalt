package com.github.auties00.smalt.capture.harness.live;

import com.github.auties00.smalt.testkit.ChildJvm;
import com.github.auties00.smalt.testkit.Scratch;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A program that takes no code of Smalt, one source file run by a JVM of its own, which answers on its standard output
 * and ends when its standard input does, so that it never outlives the test, not even one that crashed.
 */
class Child implements AutoCloseable {
    private final Process process;

    private final Writer input;

    private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();

    /**
     * Starts a program.
     *
     * @param name the name of its class
     * @param source its source
     * @param options the options of its JVM
     * @param arguments its arguments
     * @param environment what its environment has beside this process's
     */
    Child(String name, String source, List<String> options, List<String> arguments, Map<String, String> environment)
            throws IOException {
        var directory = Files.createDirectories(Scratch.directory("capture-harness"));
        var file = directory.resolve(name + ".java");
        Files.writeString(file, source);
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m"));
        command.addAll(ChildJvm.cpuArgs());
        command.addAll(options);
        command.add(file.toString());
        command.addAll(arguments);
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(environment);
        process = builder.start();
        input = process.outputWriter(StandardCharsets.UTF_8);
        var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        Thread.ofPlatform().daemon().name("child-" + name).start(() -> {
            try {
                for (var line = reader.readLine(); line != null; line = reader.readLine()) {
                    lines.add(line);
                }
            } catch (IOException closed) {
                // the program ended
            }
            lines.add("ENDED");
        });
    }

    /** {@return its process} */
    public ProcessHandle handle() {
        return process.toHandle();
    }

    /** Tells the program something. */
    void say(String line) throws IOException {
        input.write(line + "\n");
        input.flush();
    }

    /**
     * Waits for a line of the program.
     *
     * @param prefix what the line starts with; the lines before it are dropped
     * @param seconds the longest wait
     * @return the rest of the line
     */
    String await(String prefix, int seconds) throws InterruptedException {
        var said = new StringBuilder();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (true) {
            var line = lines.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (line == null || line.equals("ENDED")) {
                throw new IllegalStateException("the program did not say " + prefix + " but: " + said
                                                + (line == null ? "" : " and ended"));
            }
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).strip();
            }
            said.append(line).append('\n');
        }
    }

    /** Ends the program at once. */
    void kill() throws InterruptedException {
        process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
    }

    @Override
    public void close() throws InterruptedException {
        try {
            input.close();
        } catch (IOException gone) {
            // it ended already
        }
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            kill();
        }
    }
}

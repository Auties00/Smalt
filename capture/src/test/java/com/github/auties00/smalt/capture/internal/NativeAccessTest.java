package com.github.auties00.smalt.capture.internal;

import com.github.auties00.smalt.testkit.ChildJvm;
import com.github.auties00.smalt.testkit.Scratch;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that a JVM which denies native access to the capture module gets the documented
 * {@link com.github.auties00.smalt.capture.exception.CaptureException.Unsupported} from every device call, on every
 * operating system, and neither an empty listing nor an unchecked exception.
 */
@DisplayName("denied native access")
class NativeAccessTest {
    private static final String SOURCE = """
            import com.github.auties00.smalt.capture.VideoDevices;
            import com.github.auties00.smalt.capture.audio.AudioDevices;
            import java.util.concurrent.Callable;
            public class SmaltDeniedNativeAccess {
                static void run(String name, Callable<?> call) {
                    try {
                        System.out.println(name + " returned " + call.call());
                    } catch (Throwable failure) {
                        System.out.println(name + " " + failure.getClass().getName());
                    }
                }
                public static void main(String[] args) {
                    run("cameras", VideoDevices::cameras);
                    run("screens", VideoDevices::screens);
                    run("inputs", AudioDevices::inputs);
                    run("outputs", AudioDevices::outputs);
                }
            }
            """;

    @Test
    @DisplayName("every listing throws Unsupported when the JVM denies native access")
    void denied() throws Exception {
        var directory = Scratch.directory("native-access");
        Files.createDirectories(directory);
        var source = directory.resolve("SmaltDeniedNativeAccess.java");
        Files.writeString(source, SOURCE, StandardCharsets.UTF_8);
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(ChildJvm.cpuArgs());
        command.add("--illegal-native-access=deny");
        var modulePath = System.getProperty("jdk.module.path");
        if (modulePath != null && !modulePath.isEmpty()) {
            command.addAll(List.of("--module-path", modulePath, "--add-modules", "com.github.auties00.smalt.capture"));
        } else {
            command.addAll(List.of("--class-path", System.getProperty("java.class.path")));
        }
        command.add(source.toString());
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(2, TimeUnit.MINUTES), "the child JVM did not end");
        assertEquals(0, process.exitValue(), output);
        var unsupported = "com.github.auties00.smalt.capture.exception.CaptureException$Unsupported";
        for (var call : List.of("cameras", "screens", "inputs", "outputs")) {
            assertTrue(output.lines().anyMatch((call + " " + unsupported)::equals), call + " in:\n" + output);
        }
    }
}
